package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.EntryState
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.OutboxEntry
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.Outcome
import io.github.xerootg.gemstone.net.savedWords
import io.github.xerootg.gemstone.net.outOfReach
import io.github.xerootg.gemstone.net.troubleWords
import io.github.xerootg.gemstone.sources.feeds.Blobs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.time.Instant

/**
 * The owner's Google Keep notes and checklists, read with the notes sync and kept on the phone
 * for showing between reads.
 *
 * Reading happens only when asked ([refresh]: the lists page opening, or a pull), never in the
 * background, and picks up from the version last read. Every request passes the app's one gate,
 * so with no way to the internet nothing is tried and the line says offline at once; Google not
 * answering says it is unreachable instead. Nothing here is logged: the notes are the owner's
 * own words.
 *
 * Ticking a line shows at once and is written to the account's outbox ([outboxes], one per
 * Google account) before anything is sent; the outbox's one actor then sends it, reading what
 * changed since the last read first and building the tick from that, so it never carries words or
 * fields that another device has since changed. A later tap of the same line replaces one still
 * waiting. A tick that never left the phone (offline, Google resting, or the read before it not
 * reaching Google) waits there, still shown, and goes once the network is back ([sendWaiting]).
 * One that went with no answer is checked before it goes again: the read before it finds it
 * there, and nothing more is sent. One the service refuses is undone, and the lists read again.
 *
 * What is kept ([cache], in storage outside every backup and the settings export) is tied to the
 * account it came from: another account's, or none, is dropped. Signing out drops it too, with
 * every tick still waiting.
 */
class KeepLists(
    private val account: KeepAccount,
    private val api: KeepApi,
    private val cache: Blobs,
    private val scope: CoroutineScope,
    private val outboxes: Outboxes<Boolean>? = null,
    private val clock: () -> Instant = Instant::now,
) {
    /** What the lists page shows: the notes (null until any are known), whether a read is under way, and one line about the last one. */
    data class View(val notes: List<KeepNote>? = null, val reading: Boolean = false, val line: String? = null)

    @Serializable
    private class Kept(val account: String, val version: String? = null, val nodes: List<JsonObject> = emptyList(), val savedAt: Long? = null)

    private val lock = Mutex()

    // Under [lock], except that [forget] replaces them all at once after raising [generation].
    @Volatile private var tree = KeepTree()
    @Volatile private var version: String? = null

    // When what is kept was last brought up to date with Google, for the line shown offline.
    @Volatile private var savedAt: Long? = null
    @Volatile private var loadedFor: String? = null
    @Volatile private var generation = 0

    // Lines tapped here and not yet in the outbox, shown over what the server last said, each with
    // the tap that set it, so a tap finishing never clears a later tap's state.
    private class Pending(val checked: Boolean, val tap: Long)
    private var ticks: Map<String, Pending> = emptyMap()
    private var taps = 0L

    // Taps join the outbox one at a time, in the order made: each waits in [tapLine] and one
    // coroutine at a time works through it, started when a tap finds none at it ([draining]).
    // Both guarded by [tapLine].
    private val tapLine = ArrayDeque<suspend () -> Unit>()
    private var draining = false

    // Why the last read could not reach Google (the phone offline, or Google not answering), or
    // null when it did; under [lock].
    private var unreached: SourceTrouble? = null

    private val _view = MutableStateFlow(View())
    val view: StateFlow<View> = _view

    init {
        account.onSignOut(::forget)
    }

    /**
     * Reads what changed since the last read, in the background of the page that asked; Google
     * answering is the moment for ticks that waited for it, whatever the network did meanwhile.
     */
    fun refresh() {
        scope.launch { if (lock.withLock { read() }) sendWaiting() }
    }

    /** Ticks or unticks the line [itemId]; see the class for how it is sent. */
    fun setChecked(itemId: String, checked: Boolean) {
        val at = generation
        val tap = synchronized(this) { (++taps).also { ticks = ticks + (itemId to Pending(checked, it)) } }
        publish()
        // Joins the line of taps at once, on the tapping thread, so taps are written in the order
        // they were made; the work itself, storage included, runs in that line, off the thread.
        inLine {
            if (outboxes == null) {
                // No outbox to keep it in: sent at once, and undone when it does not go.
                lock.withLock {
                    withContext(Dispatchers.IO) {
                        if (at == generation) send(itemId, checked)
                        synchronized(this@KeepLists) { if (ticks[itemId]?.tap == tap) ticks = ticks - itemId }
                        publish()
                    }
                }
                return@inLine
            }
            val box = withContext(Dispatchers.IO) {
                val box = outbox(asOf = at)
                // The box is the account's tapped under ([outbox] read it with the generation).
                // Put without the monitor taps take, so a tap never waits on storage: a
                // sign-out since lets that box go, and a put after that keeps nothing; one
                // that landed just before it is let go here.
                val kept = box?.put(itemId, checked, coalesce = true)?.takeIf { entry ->
                    (at == generation).also { current -> if (!current) box.dismiss(entry.seq) }
                }
                // Now in the outbox, it shows from there.
                synchronized(this@KeepLists) { if (ticks[itemId]?.tap == tap) ticks = ticks - itemId }
                if (box != null && kept == null && at == generation) say(CHANGE_FAILED)
                publish()
                box?.takeIf { kept != null }
            } ?: return@inLine
            // Sent in the outbox's own turn, so the next tap is written down without waiting for it.
            scope.launch { box.deliver({ sendEntry(box, it) }, ::settled) }
        }
    }

    // Puts [work] at the end of the line of taps, never waiting: run in turn, off the caller's thread.
    private fun inLine(work: suspend () -> Unit) {
        val start = synchronized(tapLine) {
            tapLine.addLast(work)
            !draining.also { draining = true }
        }
        if (!start) return
        scope.launch {
            while (true) {
                val next = synchronized(tapLine) { tapLine.removeFirstOrNull() ?: null.also { draining = false } } ?: break
                try {
                    next()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Only the kind: a note's words never reach a log.
                    say(CHANGE_FAILED)
                }
            }
        }
    }

    /** Sends each tick left waiting, in turn, for when the network is back. */
    fun sendWaiting() {
        if (outboxes == null) return
        scope.launch {
            val box = withContext(Dispatchers.IO) { outbox() } ?: return@launch
            if (box.waiting().isEmpty()) return@launch
            box.deliver({ sendEntry(box, it) }, ::settled)
        }
    }

    // The outbox of the account signed in, after what is kept for it was read; null while signed
    // out. Given [asOf], only that generation's account: the account is read together with the
    // generation, under the monitor a sign-out raises it under, so an account signed out since
    // (and another signed in) is never the one found.
    private suspend fun outbox(asOf: Int? = null): Outbox<Boolean>? {
        val all = outboxes ?: return null
        account.open()
        val email = synchronized(this) { if (asOf != null && asOf != generation) null else account.email() } ?: return null
        return all.of(identity(email)).also { publish() }
    }

    // One tick from [box], in its turn: read, then sent, under the lists' own lock. One that
    // went with no answer before is sent the same way: the read before it finds whether it
    // arrived, and then nothing more is sent. It goes only as [box]'s own account: checked once
    // the lock is held, before anything is read or written, so a delivery that waited for the
    // lock while its account was signed out (and another signed in) sends nothing, as nobody.
    private suspend fun sendEntry(box: Outbox<Boolean>, entry: OutboxEntry<Boolean>): Outcome = lock.withLock {
        withContext(Dispatchers.IO) {
            account.open()
            val at = generation
            if (account.email()?.let(::identity) != box.identity) return@withContext Outcome.NotSent
            send(entry.target, entry.value) { at == generation && account.email()?.let(::identity) == box.identity }
        }
    }

    private fun settled(entry: OutboxEntry<Boolean>, outcome: Outcome) {
        when (outcome) {
            Outcome.NotSent, Outcome.Unknown -> say(if (unreached == SourceTrouble.Offline) WAITING else WAITING_UNREACHABLE)
            // Refused, it goes from the outbox and the line already says why.
            else -> Unit
        }
        publish()
    }

    // Under [lock]. Sends one tick, built from what the server holds now: the line may have been
    // changed elsewhere since the page last read, and a tick must never write old words back.
    // [stillAs] is asked once the access token is in hand, just before the tick goes: false (the
    // account it was made as gone meanwhile) sends nothing.
    private suspend fun send(itemId: String, checked: Boolean, stillAs: () -> Boolean = { true }): Outcome {
        if (!read()) {
            // A read that could not reach Google sent nothing: the tick waits.
            return if (unreached != null) Outcome.NotSent else Outcome.Refused(_view.value.line ?: CHANGE_FAILED)
        }
        // Already as asked (it arrived after all, or another app changed it meanwhile): nothing to send.
        if (tree.checked(itemId) == checked) return Outcome.Sent
        val node = tree.tick(itemId, checked, clock()) ?: return Outcome.Refused(CHANGE_FAILED).also { say(CHANGE_FAILED) }
        val at = generation
        val changes = try {
            val token = account.accessToken()
            if (!stillAs()) return Outcome.NotSent
            api.changes(token, version, listOf(node))
        } catch (e: KeepAccount.Trouble) {
            // A renewal that could not reach Google sent nothing: the tick waits.
            e.unreached?.let { trouble ->
                unreached = trouble
                return Outcome.NotSent
            }
            say(e.line)
            return Outcome.Refused(e.line)
        } catch (e: KeepApi.Failure) {
            if (e.kind == KeepApi.Failure.Kind.Unreachable) {
                unreached = e.trouble
                // Held back before it left, it waits; gone with no answer, it is checked before it goes again.
                return if (e.notSent) Outcome.NotSent else Outcome.Unknown
            }
            if (e.kind == KeepApi.Failure.Kind.Untrusted) {
                // Nothing went, and nothing waits: sending again will not help until the owner deals with it.
                val line = troubleWords(SourceTrouble.Untrusted, KeepAccount.SERVICE)
                say(line)
                return Outcome.Refused(line)
            }
            // The service refused it: what it holds is read again, never assumed.
            say(CHANGE_FAILED)
            read(keepLine = true)
            return Outcome.Refused(CHANGE_FAILED)
        }
        if (at != generation) return Outcome.Sent
        // A line the server could not merge, or an answer that no longer follows from the version
        // sent, did not go through as asked: what the server holds is read again.
        if (changes.upgradeRecommended) return Outcome.Refused(KeepAccount.NEEDS_UPDATE).also { say(KeepAccount.NEEDS_UPDATE) }
        if (changes.forceFullResync || changes.nodes.any { (it["mergeConflict"] as? JsonPrimitive)?.booleanOrNull == true }) {
            say(CHANGE_FAILED)
            read(keepLine = true)
            return Outcome.Refused(CHANGE_FAILED)
        }
        // The answer brings the line back with its new version; until it does, it stands as sent.
        val echoed = changes.nodes.any { (it["id"] as? JsonPrimitive)?.content == itemId }
        tree = tree.apply(if (echoed) changes.nodes else changes.nodes + node)
        version = changes.toVersion ?: version
        // More to come: the read that fetches it shows its own line when it fails.
        if (changes.truncated) {
            read()
            return Outcome.Sent
        }
        save()
        _view.value = _view.value.copy(line = null)
        publish()
        return Outcome.Sent
    }

    /**
     * Under [lock]. Reads every change since the last read, page by page, and keeps the result.
     * True when it reached the newest; otherwise the line says why. [keepLine] leaves a line
     * already shown in place when the read works.
     */
    private suspend fun read(keepLine: Boolean = false): Boolean {
        unreached = null
        if (!load()) return false
        val at = generation
        _view.value = _view.value.copy(reading = true)
        try {
            var resynced = false
            repeat(MOST_PAGES) {
                val changes = call { token -> api.changes(token, version) } ?: return false
                if (at != generation) return false
                if (changes.forceFullResync) {
                    // Asked to start over again after starting over: what came is not taken as read.
                    if (resynced) return false.also { say(REFUSED) }
                    // The server can no longer say what changed since this version: start over.
                    resynced = true
                    tree = KeepTree()
                    version = null
                    return@repeat
                }
                if (changes.upgradeRecommended) return false.also { say(KeepAccount.NEEDS_UPDATE) }
                tree = tree.apply(changes.nodes)
                version = changes.toVersion ?: version
                if (!changes.truncated) {
                    save()
                    _view.value = View(notes(), line = if (keepLine) _view.value.line else null)
                    return true
                }
            }
            // A server that never stops saying there is more: what came is kept and shown, but the
            // newest is not reached, so nothing is written on top of it until a later read gets there.
            save()
            publish()
            say(UNFINISHED)
            return false
        } finally {
            _view.value = _view.value.copy(reading = false)
        }
    }

    // One read call, with the access token asked for again once if the service turned it down.
    private suspend fun call(make: suspend (String) -> KeepApi.Changes): KeepApi.Changes? = try {
        try {
            make(account.accessToken())
        } catch (e: KeepApi.Failure) {
            if (e.kind != KeepApi.Failure.Kind.Unauthorized) throw e
            make(account.accessToken(renew = true))
        }
    } catch (e: KeepAccount.Trouble) {
        val trouble = e.unreached
        if (trouble != null) sayUnreached(trouble) else say(e.line)
        null
    } catch (e: KeepApi.Failure) {
        when (e.kind) {
            KeepApi.Failure.Kind.Unreachable -> sayUnreached(e.trouble)
            KeepApi.Failure.Kind.Untrusted -> say(troubleWords(SourceTrouble.Untrusted, KeepAccount.SERVICE))
            KeepApi.Failure.Kind.Unauthorized -> say(KeepAccount.SIGN_IN_AGAIN)
            KeepApi.Failure.Kind.Refused -> say(REFUSED)
            KeepApi.Failure.Kind.Changed -> say(KeepAccount.NEEDS_UPDATE)
        }
        null
    }

    /**
     * Under [lock]. Brings in what is kept for the signed-in account, once; false while signed
     * out. Kept notes, and ticks waiting, of another account are dropped.
     */
    private suspend fun load(): Boolean {
        account.open()
        val email = account.email() ?: return false.also { say(KeepAccount.SIGNED_OUT) }
        if (loadedFor == email) return true
        val at = generation
        val kept = cache.read(FILE)?.let { text -> runCatching { json.decodeFromString(Kept.serializer(), text) }.getOrNull() }
        // Taken in under the monitor [forget] holds, so a sign-out while the file was being read
        // wins and nothing of the old account comes back.
        val current = synchronized(this) {
            if (at != generation || account.email() != email) return@synchronized false
            if (kept?.account == email) {
                tree = KeepTree().apply(kept.nodes)
                version = kept.version
                savedAt = kept.savedAt
            } else {
                cache.write(FILE, null)
                tree = KeepTree()
                version = null
                savedAt = null
            }
            loadedFor = email
            true
        }
        if (!current) return false.also { say(KeepAccount.SIGNED_OUT) }
        // Ticks left waiting when the app last closed show again; any made as another account go.
        runCatching { outboxes?.keepOnly(setOf(identity(email))) { true } }
        publish()
        return true
    }

    /** Shows what is kept on the phone without asking Google anything, for the page as it opens. */
    fun showKept() {
        scope.launch { lock.withLock { load() } }
    }

    // Under [lock]. Kept as the server has it, without changes not yet saved. Written under the
    // same monitor [forget] deletes under, so a save racing a sign-out never brings the file back.
    private fun save() {
        val email = loadedFor ?: return
        val now = clock().toEpochMilli()
        savedAt = now
        val text = json.encodeToString(Kept.serializer(), Kept(email, version, tree.nodes.values.toList(), now))
        synchronized(this) {
            if (loadedFor != email) return
            runCatching { cache.write(FILE, text) }
        }
    }

    // Google could not be reached for [trouble]: the line says whether the phone or Google is at
    // fault, and, with lists read before, how old the ones shown are. Only being out of reach is
    // waited out: any other trouble is named as it is, with nothing left waiting for it.
    private fun sayUnreached(trouble: SourceTrouble) {
        if (!outOfReach(trouble)) {
            unreached = null
            say(troubleWords(trouble, KeepAccount.SERVICE))
            return
        }
        unreached = trouble
        _view.value = _view.value.copy(
            line = if (version == null) troubleWords(trouble, KeepAccount.SERVICE) else savedWords(trouble, KeepAccount.SERVICE, savedAt, clock().toEpochMilli()),
        )
    }

    private fun say(line: String) {
        _view.value = _view.value.copy(line = line)
    }

    // The ticks shown over what the server last said: those waiting in the outbox, under the taps not yet in it.
    private fun notes(): List<KeepNote>? {
        val email = loadedFor ?: return null
        val waiting = outboxes?.all?.value?.get(identity(email)).orEmpty().filter { it.state != EntryState.NeedsYou }.associate { it.target to it.value }
        return tree.notes(waiting + synchronized(this) { ticks.mapValues { it.value.checked } })
    }

    private fun publish() {
        _view.value = _view.value.copy(notes = notes())
    }

    // The account went: everything kept for it goes, on the phone and in memory, ticks waiting
    // included, and any read still under way finds its generation gone and keeps nothing.
    private fun forget() {
        synchronized(this) {
            generation++
            ticks = emptyMap()
            loadedFor = null
            runCatching { cache.write(FILE, null) }
            runCatching { outboxes?.keepOnly(emptySet()) { true } }
        }
        tree = KeepTree()
        version = null
        savedAt = null
        _view.value = View()
    }

    companion object {
        /** The kept notes' file, in their own folder outside backups. */
        const val FILE = "notes.json"
        private const val MOST_PAGES = 50

        const val CHANGE_FAILED = "that change did not go through: try it again"
        const val WAITING = "offline: the tick is sent once back online"
        const val WAITING_UNREACHABLE = "google keep unreachable: the tick is sent once it answers"
        const val OFFLINE_UNREAD = "offline"
        const val UNREACHABLE_UNREAD = "google keep unreachable"
        const val REFUSED = "google keep answered with an error: try again later"
        const val UNFINISHED = "not every change has been read yet: try again in a moment"

        /** Who ticks are sent as: the Google account signed in. */
        fun identity(email: String) = Identity("google keep", email, "keep")

        private val json = Json { ignoreUnknownKeys = true }
    }
}
