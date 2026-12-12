package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.net.EntryState
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.OutboxEntry
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.Outcome
import io.github.xerootg.gemstone.sources.feeds.Blobs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The listens waiting to be sent, oldest first, in the outbox of the account they were heard for
 * ([account]: one outbox per server and user, kept in [blobs]), so they outlive the app being
 * stopped or the phone restarting and only ever go to that account. Every listen goes through
 * here, even one sent at once, so it is on the phone before any attempt to send it.
 *
 * Sending goes in two steps, in the outbox's turn ([turn]): [out] writes down that the oldest few
 * are on their way before they go, and [settle] says what became of them. A turn is one
 * account's from start to end: [turn] names the account whose outbox it holds, and [out] gives
 * listens only of that account, so a sender holding that account's token never sends another
 * account's listens, however the settings change meanwhile. A batch the outbox says
 * was on its way when it is first read was left by a process killed meanwhile, and is taken to
 * have arrived and dropped: it may have reached the service, and a listen counted twice stays on
 * the owner's profile while one lost goes unnoticed. A batch this process gave out is never
 * dropped that way; only its own [settle] says what became of it, and until then [out] gives
 * nothing more, so no listen is ever on its way twice.
 *
 * At most [cap] are kept, and the oldest goes when a new one comes in full: a phone offline for
 * weeks keeps the latest of what was heard rather than refusing new listens. Signing in as
 * another account, or out, lets the listens waiting for the one before go: they are never sent
 * as anyone else.
 *
 * Read on first use, which must be off the main thread.
 */
class ListenQueue(private val blobs: Blobs, private val account: () -> ScrobbleAccount?, private val cap: Int = CAP) {
    private val outboxes = Outboxes(blobs, LANE, Listen.serializer(), cap = cap)

    // The outbox in use, and whose it is.
    private var box: Outbox<Listen>? = null

    // The batch [out] gave that is still on its way in this process, waiting for its [settle],
    // with the outbox it came from. Kept only in memory: after a restart nothing is on its way,
    // whatever the outbox says.
    private var inFlight: Pair<Outbox<Listen>, List<OutboxEntry<Listen>>>? = null

    private val _count = MutableStateFlow(0)

    /** How many wait, those out included; zero until first read. */
    val count: StateFlow<Int> = _count

    /** Reads what waits, if not yet read. Leaves alone a batch that is on its way. */
    @Synchronized
    fun load() {
        current()
        publish()
    }

    /**
     * Keeps [listen] if [wanted] still says so when the queue's lock is held, so a [clear] just
     * after that check always comes after the listen and takes it too. A listen storage cannot
     * take (the phone full) is not kept, so it is never sent from memory either: nothing on the
     * phone would then say it was ever heard.
     */
    @Synchronized
    fun add(listen: Listen, wanted: () -> Boolean = { true }) {
        if (!wanted()) return
        current()?.put(TARGET, listen, coalesce = false)
        publish()
    }

    /**
     * The oldest [most] waiting for [sentAs], in the order they were heard, written down as on
     * their way before they are given: if that cannot be written they are not given, so nothing
     * goes out that the phone could send again after a restart. Nothing while an earlier batch is
     * still on its way, and nothing when the account signed in now is not [sentAs]: the sender
     * holds that account's token, and another account's listens never go with it.
     */
    @Synchronized
    fun out(most: Int, sentAs: ScrobbleAccount): List<Listen> {
        if (inFlight != null) return emptyList()
        val keep = current()?.takeIf { it.identity == identityOf(sentAs) } ?: return emptyList()
        // Nothing goes while an earlier version's file is still there ([current] tried to move it
        // and let it go): a listen sent and gone from the outbox could otherwise be moved in again
        // from it and sent twice.
        if (blobs.has(OLD_NAME)) return emptyList()
        val batch = keep.waiting().filter { it.state == EntryState.Queued }.take(most)
        if (batch.isEmpty() || !keep.sending(batch)) return emptyList()
        inFlight = keep to batch
        return batch.map { it.value }
    }

    /**
     * Says what became of the listens [out] gave: [gone] when they were taken, or may have been,
     * so they leave the queue; otherwise they stay for later. Some may have left meanwhile, over
     * the cap. Taken out of memory first, so even when storage cannot be written they are not
     * sent again while the launcher runs; storage then still says they were on their way, which
     * drops them after a restart rather than sending them twice.
     */
    @Synchronized
    fun settle(gone: Boolean) {
        val (from, batch) = inFlight ?: return
        inFlight = null
        // Settled in the outbox it came from; one let go meanwhile keeps nothing.
        from.settle(batch, if (gone) Outcome.Sent else Outcome.NotSent)
        publish()
    }

    /**
     * Lets every listen waiting go, for every account, and the single file an earlier version
     * kept them in too, so none of them is ever moved into the next account signed in.
     */
    @Synchronized
    fun clear() {
        inFlight = null
        box = null
        outboxes.keepOnly(emptySet()) { true }
        runCatching { blobs.write(OLD_NAME, null) }
        publish()
    }

    /** The oldest [most] waiting and not on their way, in the order they were heard, leaving them waiting. */
    @Synchronized
    fun oldest(most: Int): List<Listen> = current()?.waiting().orEmpty().filter { it.state == EntryState.Queued }.take(most).map { it.value }

    /**
     * Runs [block] in the turn of the outbox of the account signed in now, named to [block]: one
     * sending at a time, in order. That account stays the turn's to its end; null when none is
     * signed in.
     */
    suspend fun <R> turn(block: suspend (ScrobbleAccount?) -> R): R {
        val (keep, signed) = synchronized(this) { current() to account() }
        if (keep == null || signed == null || keep.identity != identityOf(signed)) return block(null)
        return keep.turn { block(signed) }
    }

    // The outbox of the account signed in now, read on first use; another account's, and any
    // batch an earlier run left on its way, go then.
    private fun current(): Outbox<Listen>? {
        // Signed out, nothing is sent or kept; what waited went with the account ([clear]).
        val signed = account() ?: return null.also {
            box = null
            publish()
        }
        val identity = identityOf(signed)
        box?.takeIf { it.identity == identity }?.let { found ->
            // A settings import may have put an earlier version's file back meanwhile.
            if (blobs.has(OLD_NAME)) moveOld(found)
            return found
        }
        inFlight = null
        outboxes.keepOnly(setOf(identity)) { true }
        val found = outboxes.of(identity)
        moveOld(found)
        // On its way when an earlier run ended: it may have arrived, so it is never sent again.
        found.entries.value.filter { it.maybeArrived || it.state == EntryState.Sending }.forEach { found.dismiss(it.seq) }
        box = found
        publish()
        return found
    }

    // The single file an earlier version kept every listen in, moved into [into] once; a batch it
    // says was out was left by a run killed meanwhile, and is dropped as one would be now. Safe
    // to stop at any point and run again: a listen already in [into] is not put again (two
    // listens are the same listen when every field matches, the time it began included), and the
    // file is only let go once every listen in it is in [into]. One storage cannot take stops the
    // move, and the file is left holding it and those after it, for the next time.
    private fun moveOld(into: Outbox<Listen>) {
        val old = try {
            blobs.read(OLD_NAME)?.let { json.decodeFromString(OldHeld.serializer(), it) }
        } catch (e: Exception) {
            null
        } ?: return
        into.load()
        val there = into.entries.value.mapTo(HashSet()) { it.value }
        val moving = old.listens.drop(old.out)
        for ((index, listen) in moving.withIndex()) {
            if (listen in there) continue
            if (into.put(TARGET, listen, coalesce = false) == null) {
                runCatching { blobs.write(OLD_NAME, json.encodeToString(OldHeld.serializer(), OldHeld(moving.drop(index)))) }
                return
            }
        }
        runCatching { blobs.write(OLD_NAME, null) }
    }

    private fun identityOf(account: ScrobbleAccount) = Identity(account.address, account.user, LANE)

    private fun publish() {
        _count.value = box?.entries?.value?.size ?: 0
    }

    /** The file an earlier version kept: the listens, oldest first, and how many at the front were out. */
    @Serializable
    private class OldHeld(val listens: List<Listen> = emptyList(), val out: Int = 0)

    companion object {
        /**
         * The listens waiting in [blobs] as one file named [OLD_NAME], in the form an earlier
         * version kept them, for the settings export; one written back there (an import) replaces
         * every outbox of listens and is moved into the outbox of the account signed in the next
         * time the queue is used.
         */
        fun asOneFile(blobs: Blobs): Blobs = object : Blobs {
            // Every listen waiting: those in the outboxes, then those an earlier version's file
            // still holds (a move stopped part way), its batch that was out left behind as a
            // move would leave it, and none counted twice.
            override fun read(name: String): String? {
                if (name != OLD_NAME) return blobs.read(name)
                // Read only, so a live queue writing meanwhile loses nothing to the export.
                val listens = Outboxes(blobs, LANE, Listen.serializer()).snapshot().values.flatMap { entries ->
                    entries.filter { it.state == EntryState.Queued }.map { it.value }
                }
                val old = try {
                    blobs.read(OLD_NAME)?.let { json.decodeFromString(OldHeld.serializer(), it) }
                } catch (e: Exception) {
                    null
                }
                if (listens.isEmpty()) return blobs.read(OLD_NAME)
                val there = listens.toHashSet()
                val left = old?.let { it.listens.drop(it.out) }.orEmpty().filter { it !in there }
                return json.encodeToString(OldHeld.serializer(), OldHeld(listens + left))
            }

            override fun has(name: String) = if (name == OLD_NAME) read(name) != null else blobs.has(name)

            // The listens written back replace every listen waiting, in whichever account's outbox.
            override fun write(name: String, text: String?) {
                if (name == OLD_NAME) Outboxes(blobs, LANE, Listen.serializer()).let { boxes -> boxes.stored().forEach { boxes.drop(it.identity) } }
                blobs.write(name, text)
            }

            override fun names() = blobs.names()
        }

        /**
         * The most kept: some two and a half days of songs heard without a break (weeks of
         * ordinary listening), a few hundred kilobytes on the phone, and no more than the
         * service takes in one request.
         */
        const val CAP = 1000

        /** The single file of listens an earlier version kept, moved into the outbox when found. */
        internal const val OLD_NAME = "listens.json"

        private const val LANE = "listenbrainz"
        private const val TARGET = "listen"

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
