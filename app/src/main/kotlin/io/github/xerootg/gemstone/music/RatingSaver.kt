package io.github.xerootg.gemstone.music

import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Ratings
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.EntryState
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.OutboxEntry
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.Outcome
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How long the line saying a rating was not saved stays up. */
const val NotSavedMs = 3_000L

/** How long a rating waits before it is saved, in case another tap steps past it. */
const val SettleMs = 500L

/**
 * Every rating the owner sets, from the heart or a menu, goes through here. It lives as long
 * as the app, in [scope], so a slow save still reports how it went after the screen that asked
 * has gone.
 *
 * A new rating shows at once in [pending] while it is saved. It waits [settleMs] first, and one
 * that a later tap for the same song has replaced by then is never saved: stepping through a
 * look on the way to another does not change the server for the look passed over.
 *
 * A rating of a server's song goes through that account's outbox ([outboxes], one per identity,
 * as [identityOf] names it): written down on the phone first, then sent by the outbox's one
 * actor, the newest rating of each song replacing any still waiting for it, and read again just
 * before it goes, so an older rating can never land after a newer one. A rating its server could
 * not be reached for waits there, still shown, and goes when the network is back ([sendWaiting]);
 * setting a rating again changes nothing, so one that may have arrived is simply sent again. A
 * rating the server refuses goes, and the song shows what the source holds. Signing an account in
 * to another server or as another user is another identity: what waited for the old one is let
 * go with its outbox, never sent as the new one.
 *
 * A rating of a source with no identity (the phone's own music) is saved at once, each source in
 * turn and in the order set, so sources do not wait on each other. Only the last rating set for a
 * song says how it went; a failure becomes [notice] for [holdMs], and goes to that rating's own
 * `onTrouble`.
 *
 * A server that has just failed answers a rating at once with that failure; [retry] asks the
 * servers again first, for a rating the owner explicitly tried again.
 */
class RatingSaver(
    private val source: MediaSource,
    private val scope: CoroutineScope,
    private val retry: () -> Unit = {},
    private val holdMs: Long = NotSavedMs,
    private val settleMs: Long = SettleMs,
    private val outboxes: Outboxes<Rating>? = null,
    private val identityOf: (String) -> Identity? = { null },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** The line saying the last rating set for [id] was not saved. */
    class Notice(val id: MediaId, val line: String)

    private val _pending = MutableStateFlow<Map<MediaId, Rating>>(emptyMap())

    /** Ratings set but not yet saved, by song; each shows in place of what the source knew. */
    val pending: StateFlow<Map<MediaId, Rating>> = _pending

    private val _notice = MutableStateFlow<Notice?>(null)
    val notice: StateFlow<Notice?> = _notice

    // Ratings tapped and not yet in an outbox (or, for a source without one, not yet saved).
    private val taps = MutableStateFlow<Map<MediaId, Rating>>(emptyMap())

    // Puts into the outboxes, one at a time.
    private val putting = Mutex()

    // One queue of saves per source without an outbox, by source name; guarded by itself.
    private val locks = HashMap<String, Mutex>()

    // The latest tap of each song still settling or saving, so only the last reports. Taps are
    // numbered from one counter that only goes up, never from what is in this map, so a tap that
    // ended can never share its number with a later one. Both guarded by [latest].
    private val latest = HashMap<MediaId, Long>()
    private var lastTap = 0L

    // For each entry put by a tap in this run, by its outbox's identity and its place there, that
    // tap's own `onTrouble`; it says how its first attempt went. A rating sent again later from
    // the outbox goes quietly. Guarded by itself.
    private val live = HashMap<Pair<Identity, Long>, (SourceTrouble) -> Unit>()

    // Why the last attempt at each entry did not go, for the line saying so. Guarded by [live].
    private val why = HashMap<Pair<Identity, Long>, SourceTrouble>()

    init {
        // Ratings left waiting when the app last closed show again, under any set since.
        if (outboxes != null) scope.launch { outboxes.all.collect { recompute() } }
    }

    /** What to show for [id]: a rating still saving, or else what the source knows. */
    fun shown(id: MediaId, ratings: Ratings, pending: Map<MediaId, Rating> = _pending.value): Rating = pending[id] ?: ratings[id]

    /** Sets [id] to [rating]; [again] when the owner asked to try a failed one again. */
    fun set(id: MediaId, rating: Rating, again: Boolean = false, onTrouble: (SourceTrouble) -> Unit = {}) {
        if (again) retry()
        // Who the song's account is as it is tapped: a tap saved after the account was signed in
        // again as someone else is not saved at all.
        val tappedAs = identityOf(id.source)
        val mine = synchronized(latest) { (++lastTap).also { latest[id] = it } }
        taps.update { it + (id to rating) }
        recompute()
        // Started at once on the caller's thread, and every one waits as long, so each joins
        // its queue in the order it was set.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(settleMs)
            save(id, rating, mine, tappedAs, onTrouble)
        }
    }

    /** Has every outbox send what waits in it, each rating once, for when the network is back. */
    fun sendWaiting() {
        val boxes = outboxes ?: return
        scope.launch { for (box in boxes.loaded()) launch(io) { deliver(box) } }
    }

    private suspend fun save(id: MediaId, rating: Rating, mine: Long, tappedAs: Identity?, onTrouble: (SourceTrouble) -> Unit) {
        if (!isLatest(id, mine)) return
        if (identityOf(id.source) != tappedAs) {
            // Signed in again as someone else while it settled: it was set for the account before.
            finish(id, mine)
            return
        }
        val box = outboxes?.let { all -> tappedAs?.let { withContext(io) { all.of(it) } } }
        if (box == null) {
            // No outbox for it: saved now, as it always was.
            saveNow(id, rating, mine, onTrouble)
            return
        }
        // Put only while still the latest tap, checked under the same lock a newer tap counts
        // itself under, so an older tap can never be put after a newer one; and only while the
        // song's account is still who it was tapped as, read again now that the outbox is loaded,
        // since signing in as someone else may have let that outbox go meanwhile.
        // Puts take turns on [putting], off the main thread; the tap counter's lock is only held
        // to read it, never across the disk, so a tap is never kept waiting on storage. A newer
        // tap counted while this one is put waits for its own turn, so lands after it.
        var kept: OutboxEntry<Rating>? = null
        var stale = false
        val current = withContext(io) {
            putting.withLock {
                isLatest(id, mine).also {
                    if (!it) return@also
                    if (identityOf(id.source) != tappedAs) stale = true else kept = box.put(id.encoded, rating, coalesce = true)
                }
            }
        }
        if (!current) return
        // Read once more after the put: an account changed between the check and the put has
        // its outbox swept after it changed, so what was just put is let go here.
        if (!stale && identityOf(id.source) != tappedAs) {
            stale = true
            kept?.let { entry -> withContext(io) { box.dismiss(entry.seq) } }
        }
        if (stale) {
            // Set for the account before: never saved, and nothing to say.
            finish(id, mine)
            return
        }
        val entry = kept ?: run {
            // The phone could not keep it: sending it now, outside the outbox, could land before a
            // rating still waiting there, so it is not saved, and says so.
            finish(id, mine)
            onTrouble(SourceTrouble.Failed)
            show(Notice(id, NOT_KEPT))
            return
        }
        synchronized(live) { live[box.identity to entry.seq] = onTrouble }
        // Now on the phone, the outbox shows it; the tap does no longer, unless set again meanwhile.
        finish(id, mine)
        withContext(io) { deliver(box) }
    }

    // Off the main thread: every step of a round writes the outbox to storage.
    private suspend fun deliver(box: Outbox<Rating>) = box.deliver({ send(box, it) }, { entry, outcome -> settled(box, entry, outcome) })

    // Ends tap [mine] of [id]: shown no longer as a tap, unless set again meanwhile.
    private fun finish(id: MediaId, mine: Long) {
        synchronized(latest) {
            if (latest[id] == mine) {
                latest.remove(id)
                taps.update { it - id }
            }
        }
        recompute()
    }

    // One attempt at a rating waiting in [box]. It goes only while the song's account is still the
    // box's identity: an account signed in again as someone else meanwhile sends nothing of it,
    // and its box is let go.
    private suspend fun send(box: Outbox<Rating>, entry: OutboxEntry<Rating>): Outcome {
        val id = MediaId.decode(entry.target) ?: return Outcome.Refused(notSavedLine(SourceTrouble.Failed))
        if (identityOf(id.source) != box.identity) return Outcome.NotSent
        val trouble = source.rate(id, entry.value, box.identity) ?: return Outcome.Sent
        // Its source was replaced by one for someone else just now: nothing went.
        if (trouble == SourceTrouble.SignedOut && identityOf(id.source) != box.identity) return Outcome.NotSent
        synchronized(live) { why[box.identity to entry.seq] = trouble }
        return when (trouble) {
            // Setting a rating again changes nothing, so it waits and goes again whether it arrived or not.
            SourceTrouble.Offline, SourceTrouble.Unreachable -> Outcome.NotSent
            else -> Outcome.Refused(notSavedLine(trouble))
        }
    }

    private fun settled(box: Outbox<Rating>, entry: OutboxEntry<Rating>, outcome: Outcome) {
        val id = MediaId.decode(entry.target) ?: return
        val key = box.identity to entry.seq
        val (onTrouble, trouble) = synchronized(live) { live.remove(key) to why.remove(key) }
        // A newer rating of the song set since says how it went itself.
        val newer = synchronized(latest) { id in latest } || outboxes?.all?.value?.get(box.identity)?.any { it.target == entry.target && it.seq > entry.seq } == true
        when (outcome) {
            Outcome.Sent -> _notice.update { it?.takeUnless { notice -> notice.id == id } }
            // Not sent with no trouble heard: its account is someone else now, and it says nothing.
            Outcome.NotSent, Outcome.Unknown -> if (onTrouble != null && !newer && (trouble != null || outcome == Outcome.Unknown)) scope.launch { show(Notice(id, waitingLine(trouble ?: SourceTrouble.Unreachable))) }
            is Outcome.Refused -> if (!newer) {
                trouble?.let { onTrouble?.invoke(it) }
                scope.launch { show(Notice(id, outcome.line)) }
            }
        }
    }

    // Saves the rating set as turn [mine] for [id], if it is still the latest, and says how it went,
    // for a source with no outbox: each source's saves go one at a time, in the order set.
    private suspend fun saveNow(id: MediaId, rating: Rating, mine: Long, onTrouble: (SourceTrouble) -> Unit) {
        val lock = synchronized(locks) { locks.getOrPut(id.source) { Mutex() } }
        val trouble = lock.withLock {
            val trouble = if (isLatest(id, mine)) source.rate(id, rating) else null
            val last = synchronized(latest) { (latest[id] == mine).also { if (it) latest.remove(id) } }
            if (!last) return
            trouble
        }
        // Shown no longer, unless the owner has set the song again meanwhile.
        taps.update { if (synchronized(latest) { id in latest }) it else it - id }
        recompute()
        if (trouble == null) {
            _notice.update { it?.takeUnless { notice -> notice.id == id } }
            return
        }
        onTrouble(trouble)
        show(Notice(id, notSavedLine(trouble)))
    }

    // What shows: the ratings waiting in every outbox, under the taps not yet in one.
    // Worked out and published under one lock, so an older picture is never published over a newer one.
    private fun recompute() = synchronized(_pending) {
        val waiting = HashMap<MediaId, Rating>()
        outboxes?.all?.value?.values?.forEach { entries ->
            for (entry in entries) {
                if (entry.state == EntryState.NeedsYou) continue
                MediaId.decode(entry.target)?.let { waiting[it] = entry.value }
            }
        }
        _pending.value = waiting + taps.value
    }

    private suspend fun show(notice: Notice) {
        _notice.value = notice
        delay(holdMs)
        _notice.compareAndSet(notice, null)
    }

    private fun isLatest(id: MediaId, mine: Long) = synchronized(latest) { latest[id] == mine }

    private companion object {
        const val NOT_KEPT = "not saved: this phone could not keep it"
    }
}
