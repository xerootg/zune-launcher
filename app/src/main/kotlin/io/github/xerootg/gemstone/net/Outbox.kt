package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.sources.feeds.Blobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/*
 * The one way every feature sends a change that must not be lost: written down on the phone
 * first, then sent by one actor per account, in order.
 */

/**
 * Who a change was made as: the server's address, the user there, and the account on this phone.
 * A change is only ever sent as the identity it was made under: signing the same account in to
 * another server or as another user is another identity, with an outbox of its own.
 */
@Serializable
data class Identity(val server: String, val user: String, val account: String) {
    /** A file name for it that says nothing of who it is. */
    val fileKey: String
        get() = MessageDigest.getInstance("SHA-256").digest("$server\n$user\n$account".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
}

/** Where an entry stands. */
@Serializable
enum class EntryState {
    /** Waiting to be sent. */
    Queued,

    /** On its way: written down before it went, so a run that dies meanwhile knows it may have arrived. */
    Sending,

    /** Sent, and no answer came: it may have arrived, so its sender checks before sending it again. */
    Unknown,

    /** The server took it and said no, for a reason sending again will not fix: it waits for the owner, with [OutboxEntry.line]. */
    NeedsYou,
}

/**
 * One change waiting, of the feature's own type [T]: [target] names what it changes (a song, a
 * line, a task; a create has one of its own), [seq] is its place in line, [madeAt] when it was
 * made, and [line] why it needs the owner, when it does.
 *
 * [maybeArrived] says it once went with no answer, so it may be on the server already. It is a
 * fact about the entry, not a step it is at: it outlives every later state (on its way again, not
 * sent, waiting for the owner, put back in line) and goes only with the entry, so its sender
 * always checks before sending it again.
 */
@Serializable
data class OutboxEntry<T>(
    val seq: Long,
    val target: String,
    val value: T,
    val madeAt: Long,
    val state: EntryState = EntryState.Queued,
    val line: String? = null,
    val maybeArrived: Boolean = false,
) {
    /** Whether it waits for its sender: queued, or sent with no answer. */
    val waiting: Boolean get() = state == EntryState.Queued || state == EntryState.Unknown
}

/** What became of one attempt to send. */
sealed interface Outcome {
    /** The server took it. */
    data object Sent : Outcome

    /** It never left the phone (no network, its server resting, the connection refused): it stays, and this round ends. */
    data object NotSent : Outcome

    /** It went and no answer came: it stays, marked, to be checked before it is sent again, and this round ends. */
    data object Unknown : Outcome

    /** The server took it and said no; [keep] leaves it waiting for the owner with [line], otherwise it goes. */
    data class Refused(val line: String, val keep: Boolean = false) : Outcome
}

/**
 * The changes waiting to be sent as one [identity], kept in [blobs] so they outlive the app.
 *
 * Every change is written down before [put] returns, so a screen only says a change was made once
 * it is on the phone. One actor sends them, one turn at a time ([turn]), in the order made: a
 * round of [deliver] and a feature's live write (a place reported while playing, say) take turns,
 * so neither can land between the other's read and write. Each entry is read again under the
 * turn just before it goes, never from an older copy.
 *
 * A change to a target that coalesces (a rating, a place, a tick) replaces any entry for it not
 * waiting for the owner, so only the newest is kept: a request already in flight still finishes,
 * its settling finds nothing left to settle, and the newest follows it. A create
 * keeps a target of its own and goes exactly once: never dropped, and when the server refuses it
 * for good it stays, waiting for the owner ([EntryState.NeedsYou]), until the owner acts.
 *
 * Each attempt ends one of four ways ([Outcome]): sent; not sent at all, which puts it back as it
 * was; sent with no answer, which marks it [OutboxEntry.maybeArrived] for its sender to check
 * before sending again; or refused. An entry on its way when the app died is found marked the
 * same way the next time. Once marked, an entry stays marked until it goes: a later attempt that
 * never left, or a refusal it waits on the owner for, leaves it [EntryState.Unknown] again when
 * it is back in line.
 *
 * [drop] lets everything go and keeps nothing written after: the identity is gone. Storage is
 * touched under one lock, the generation checked inside it, so a send finishing after a drop
 * never brings an entry back. Every call reads or writes storage: never on the main thread.
 */
class Outbox<T> internal constructor(
    val identity: Identity,
    private val blobs: Blobs,
    private val name: String,
    serializer: KSerializer<T>,
    private val clock: () -> Long,
    private val cap: Int,
    private val published: (Identity, List<OutboxEntry<T>>) -> Unit,
) {
    @Serializable
    private class Stored<T>(val identity: Identity, val next: Long = 1, val entries: List<OutboxEntry<T>> = emptyList())

    private val format = Stored.serializer(serializer)
    private val lock = Any()

    // All under [lock].
    private var loaded = false
    private var next = 1L
    private var held = emptyList<OutboxEntry<T>>()
    private var generation = 0
    private var dropped = false
    private var retiring = false

    private val turns = Mutex()

    private val _entries = MutableStateFlow<List<OutboxEntry<T>>>(emptyList())

    /** Every entry, in line, as stored; empty until first read. */
    val entries: StateFlow<List<OutboxEntry<T>>> = _entries

    /** Reads what is stored, once. Entries left on their way by an earlier run are marked as maybe arrived. */
    fun load() = synchronized(lock) { ensure() }

    /**
     * Writes [value] down for [target], after everything waiting; [coalesce] lets it replace what
     * still waits for the same target. The entry as stored, or null when it could not be written
     * (storage full), and then nothing was kept.
     */
    fun put(target: String, value: T, coalesce: Boolean): OutboxEntry<T>? = synchronized(lock) {
        ensure()
        if (dropped) return null
        val entry = OutboxEntry(next, target, value, clock())
        var all = (if (coalesce) held.filter { it.target != target || it.state == EntryState.NeedsYou } else held) + entry
        // Over the cap, the oldest go: the latest of what was made is worth more.
        if (all.size > cap) all = all.drop(all.size - cap)
        if (!store(next + 1, all)) return null
        entry
    }

    /** The entries waiting, in line, as they are now. */
    fun waiting(): List<OutboxEntry<T>> = synchronized(lock) { ensure().filter { it.waiting } }

    /** Lets [seq] go, whatever its state: the owner let a change that needs them go. */
    fun dismiss(seq: Long) = synchronized(lock) {
        ensure()
        store(next, held.filter { it.seq != seq })
    }

    /** Lets every entry for [target] go: a newer write of it reached the server by another way. */
    fun forget(target: String) = synchronized(lock) {
        ensure()
        if (held.any { it.target == target && it.state != EntryState.Sending }) store(next, held.filter { it.target != target || it.state == EntryState.Sending })
    }

    /**
     * Puts every entry waiting for the owner back in line: the owner did what it needed (chose a
     * project, signed in again). [edit] gives each its value as it goes back, for an owner's
     * choice that changes it (a new project for a task the old one refused); it keeps its place,
     * its target and its mark that it may have arrived, so its sender still checks first.
     */
    fun retryNeedsYou(edit: (OutboxEntry<T>) -> T = { it.value }) = synchronized(lock) {
        ensure()
        if (held.any { it.state == EntryState.NeedsYou }) {
            store(next, held.map { if (it.state == EntryState.NeedsYou) it.copy(value = edit(it), state = backInLine(it), line = null) else it })
        }
    }

    /** Lets everything go, on the phone and in memory; nothing begun before is kept after. */
    fun drop() = synchronized(lock) {
        generation++
        dropped = true
        loaded = true
        held = emptyList()
        runCatching { blobs.write(name, null) }
        publish()
    }

    /**
     * Lets everything go as [drop] does, but only once the turn running now (a round with a change
     * on its way, say) has ended: for an identity about to be replaced, so nothing of this outbox
     * is still on its way when the new identity's sources are built. The running turn sends
     * nothing more from the moment this is called.
     */
    suspend fun retire() {
        synchronized(lock) { retiring = true }
        turns.withLock { drop() }
    }

    /** Runs [block] as one turn of the actor: alone, after every turn asked for before it. */
    suspend fun <R> turn(block: suspend Turn.() -> R): R = turns.withLock {
        Turn(synchronized(lock) { generation }).block()
    }

    /** What a turn may do, all of it checked against the generation the turn began in. */
    inner class Turn internal constructor(private val generation: Int) {
        /** Whether the outbox is still the one this turn began in. */
        val open: Boolean get() = synchronized(lock) { !dropped && !retiring && this.generation == this@Outbox.generation }

        /** The entries waiting, in line, read now. */
        fun waiting(): List<OutboxEntry<T>> = this@Outbox.waiting()

        /** Writes [value] down for [target], as [put] does, from inside a turn. */
        fun put(target: String, value: T, coalesce: Boolean): OutboxEntry<T>? = if (open) this@Outbox.put(target, value, coalesce) else null

        /** Lets every entry for [target] go, as [forget] does. */
        fun forget(target: String) {
            if (open) this@Outbox.forget(target)
        }

        /** Writes down that [these] are on their way, before they go; false when that cannot be written, and then they must not go. */
        fun sending(these: List<OutboxEntry<T>>): Boolean = synchronized(lock) { open && this@Outbox.sending(these) }

        /** Says what became of [these], as [outcome]; an entry let go or replaced meanwhile stays gone. */
        fun settle(these: List<OutboxEntry<T>>, outcome: Outcome) = synchronized(lock) {
            if (open) this@Outbox.settle(these, outcome)
        }
    }

    /**
     * Writes down that [these] are on their way, before they go; false when that cannot be written,
     * and then they must not go. For a lane that sends in batches of its own, in its own [turn].
     * False too, marking nothing, when any of them is no longer waiting as it was read (replaced
     * by a newer change, or let go, since): what goes is always what is stored now.
     */
    fun sending(these: List<OutboxEntry<T>>): Boolean = synchronized(lock) {
        ensure()
        val now = held.associateBy { it.seq }
        if (these.any { now[it.seq] != it || !it.waiting }) return@synchronized false
        val seqs = these.mapTo(HashSet()) { it.seq }
        store(next, held.map { if (it.seq in seqs) it.copy(state = EntryState.Sending) else it })
    }

    // Under [lock]: the first entry waiting and not in [tried], chosen and written down as on its
    // way in one step, so a newer change put meanwhile can never leave an older one going out
    // unmarked; null when none waits or that cannot be written. Given as it was in line.
    private fun claim(tried: Set<Long>): OutboxEntry<T>? {
        val entry = ensure().firstOrNull { it.waiting && it.seq !in tried } ?: return null
        return entry.takeIf { store(next, held.map { if (it.seq == entry.seq) entry.copy(state = EntryState.Sending) else it }) }
    }

    /** Says what became of [these], as [outcome]; an entry let go or replaced meanwhile stays gone. */
    fun settle(these: List<OutboxEntry<T>>, outcome: Outcome) {
        synchronized(lock) {
            ensure()
            if (dropped) return
            val seqs = these.mapTo(HashSet()) { it.seq }
            val after = when (outcome) {
                Outcome.Sent -> held.filter { it.seq !in seqs }
                Outcome.NotSent -> held.map { if (it.seq in seqs && it.state == EntryState.Sending) it.copy(state = backInLine(it)) else it }
                Outcome.Unknown -> held.map { if (it.seq in seqs) it.copy(state = EntryState.Unknown, maybeArrived = true) else it }
                is Outcome.Refused -> if (outcome.keep) {
                    held.map { if (it.seq in seqs) it.copy(state = EntryState.NeedsYou, line = outcome.line) else it }
                } else {
                    held.filter { it.seq !in seqs }
                }
            }
            // Not written, it stays in memory as settled: what is stored then errs towards a check.
            if (!store(next, after)) {
                held = after
                publish()
            }
        }
    }

    /**
     * One round: sends each entry waiting, in line, with [send], read again just before it goes,
     * until none is left or one is not sent or not answered (the server is gone for now). What
     * became of each is given to [settled]. A failure [send] did not foresee counts as sent with
     * no answer, since the change may have gone.
     */
    suspend fun deliver(send: suspend (OutboxEntry<T>) -> Outcome, settled: (OutboxEntry<T>, Outcome) -> Unit = { _, _ -> }) = turn {
        val tried = HashSet<Long>()
        while (open) {
            // Chosen and marked in one step under the storage lock; what is given to [send] is
            // the entry as stored now, as it was in line.
            val entry = synchronized(lock) { if (open) claim(tried) else null } ?: break
            tried += entry.seq
            val outcome = try {
                send(entry)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { settle(listOf(entry), Outcome.Unknown) }
                throw e
            } catch (e: Exception) {
                Outcome.Unknown
            }
            settle(listOf(entry), outcome)
            settled(entry, outcome)
            if (outcome == Outcome.NotSent || outcome == Outcome.Unknown) break
        }
    }

    // Under [lock]: what is stored, read once.
    private fun ensure(): List<OutboxEntry<T>> {
        if (loaded) return held
        loaded = true
        val stored = try {
            blobs.read(name)?.let { json.decodeFromString(format, it) }
        } catch (e: Exception) {
            // A file this version cannot read holds nothing that can still be sent.
            null
        }?.takeIf { it.identity == identity }
        if (stored != null) {
            next = stored.next
            held = stored.entries.map {
                when {
                    it.state == EntryState.Sending -> it.copy(state = EntryState.Unknown, maybeArrived = true)
                    // Written by a version that kept the mark in the state alone.
                    it.state == EntryState.Unknown && !it.maybeArrived -> it.copy(maybeArrived = true)
                    else -> it
                }
            }
            if (held != stored.entries) runCatching { write(held) }
        }
        publish()
        return held
    }

    // Under [lock]: keeps [all], on the phone first; false, changing nothing, when it cannot be written.
    private fun store(nextSeq: Long, all: List<OutboxEntry<T>>): Boolean {
        if (dropped) return false
        try {
            blobs.write(name, if (all.isEmpty()) null else json.encodeToString(format, Stored(identity, nextSeq, all)))
        } catch (e: Exception) {
            return false
        }
        next = nextSeq
        held = all
        publish()
        return true
    }

    // Where an entry goes when it is back in line: checked first if it may have arrived.
    private fun backInLine(entry: OutboxEntry<T>) = if (entry.maybeArrived) EntryState.Unknown else EntryState.Queued

    private fun write(all: List<OutboxEntry<T>>) =
        blobs.write(name, if (all.isEmpty()) null else json.encodeToString(format, Stored(identity, next, all)))

    private fun publish() {
        _entries.value = held
        published(identity, held)
    }

    internal companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        /** The entries stored in [name] for [identity], read only: nothing is loaded, marked or written back. */
        internal fun <T> peek(blobs: Blobs, name: String, serializer: KSerializer<T>, identity: Identity): List<OutboxEntry<T>> = try {
            blobs.read(name)?.let { json.decodeFromString(Stored.serializer(serializer), it) }?.takeIf { it.identity == identity }?.entries.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }
}

/**
 * Every [Outbox] of one kind of change ([lane]: ratings, places, ticks), one per identity, kept
 * in [blobs]. [all] shows every entry of every outbox loaded, for screens that show waiting
 * changes in place. An identity let go ([drop], [keepOnly]) loses its outbox and its file, so
 * nothing made under it is ever sent as anyone else.
 */
class Outboxes<T>(
    private val blobs: Blobs,
    private val lane: String,
    private val serializer: KSerializer<T>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cap: Int = Int.MAX_VALUE,
) {
    private val boxes = HashMap<Identity, Outbox<T>>()

    private val _all = MutableStateFlow<Map<Identity, List<OutboxEntry<T>>>>(emptyMap())

    /** Every entry of every outbox loaded, by identity. */
    val all: StateFlow<Map<Identity, List<OutboxEntry<T>>>> = _all

    /** The outbox for [identity], read from the phone on first use. */
    fun of(identity: Identity): Outbox<T> = synchronized(boxes) {
        boxes.getOrPut(identity) { Outbox(identity, blobs, fileOf(identity), serializer, clock, cap, ::published) }
    }.also { it.load() }

    /** Every outbox loaded so far. */
    fun loaded(): List<Outbox<T>> = synchronized(boxes) { boxes.values.toList() }

    /** Lets [identity]'s outbox go, file and all. */
    fun drop(identity: Identity) {
        val box = synchronized(boxes) { boxes.remove(identity) } ?: Outbox(identity, blobs, fileOf(identity), serializer, clock, cap) { _, _ -> }
        box.drop()
        _all.update { it - identity }
    }

    /**
     * Lets [identity]'s outbox go, file and all, once its turn running now has ended
     * ([Outbox.retire]): call before the identity's account is signed in as someone else.
     */
    suspend fun retire(identity: Identity) {
        val box = synchronized(boxes) { boxes[identity] }
        if (box != null) box.retire()
        drop(identity)
    }

    /**
     * Lets go every outbox on the phone, loaded or not, whose identity [mine] claims and [keep]
     * does not hold: an account signed out, or signed in again as someone else. Loads the rest.
     */
    fun keepOnly(keep: Set<Identity>, mine: (Identity) -> Boolean) {
        for (name in runCatching { blobs.names() }.getOrDefault(emptyList())) {
            if (!name.startsWith("$lane-")) continue
            val identity = identityIn(name) ?: continue
            if (!mine(identity)) continue
            if (identity in keep) of(identity) else drop(identity)
        }
        synchronized(boxes) { boxes.keys.filter { mine(it) && it !in keep } }.forEach(::drop)
    }

    /**
     * What every outbox on the phone holds, by identity, read only: unlike [stored], nothing is
     * loaded, so nothing is marked or written back, and a live outbox writing meanwhile loses
     * nothing to it. For an export.
     */
    fun snapshot(): Map<Identity, List<OutboxEntry<T>>> = runCatching { blobs.names() }.getOrDefault(emptyList())
        .filter { it.startsWith("$lane-") }
        .mapNotNull { identityIn(it) }
        .associateWith { Outbox.peek(blobs, fileOf(it), serializer, it) }

    /** Every outbox on the phone, loaded or not, read without letting any go. */
    fun stored(): List<Outbox<T>> = runCatching { blobs.names() }.getOrDefault(emptyList())
        .filter { it.startsWith("$lane-") }
        .mapNotNull { identityIn(it) }
        .map(::of)

    private fun published(identity: Identity, entries: List<OutboxEntry<T>>) {
        val live = synchronized(boxes) { boxes[identity] != null }
        _all.update { if (live) it + (identity to entries) else it - identity }
    }

    // The identity a stored file was written for, without trusting its name.
    private fun identityIn(name: String): Identity? = try {
        blobs.read(name)?.let { json.decodeFromString(Header.serializer(), it).identity }?.takeIf { fileOf(it) == name }
    } catch (e: Exception) {
        null
    }

    private fun fileOf(identity: Identity) = "$lane-${identity.fileKey}.json"

    @Serializable
    private class Header(val identity: Identity)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** Runs a round of [box] in [scope] with [send], telling [settled] what became of each. */
fun <T> CoroutineScope.deliverLater(box: Outbox<T>, send: suspend (OutboxEntry<T>) -> Outcome, settled: (OutboxEntry<T>, Outcome) -> Unit = { _, _ -> }) =
    launch { box.deliver(send, settled) }

/**
 * What an attempt that failed with [error] came to: never sent when the request certainly never
 * left ([neverLeft]); otherwise, when the server could not be reached, sent with no answer; and
 * for any other failure, refused, with [line] saying why.
 */
fun outcomeOf(error: Throwable, line: (io.github.xerootg.gemstone.media.SourceTrouble) -> String, keep: Boolean = false): Outcome {
    if (neverLeft(error)) return Outcome.NotSent
    val trouble = classify(error)
    return if (outOfReach(trouble)) Outcome.Unknown else Outcome.Refused(line(trouble), keep)
}
