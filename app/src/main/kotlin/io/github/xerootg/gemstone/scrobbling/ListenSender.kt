package io.github.xerootg.gemstone.scrobbling

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends what [Scrobbler] finds to the account in [settings]: playing-now reports one at a time
 * and never again, and listens through [queue], oldest first, in batches.
 *
 * A listen is taken off the queue only when the service answers that it took it, with two
 * exceptions. Listens the service turns down as malformed would never be taken, so they are sent
 * in smaller and smaller batches until the one at fault is found, and that one is dropped. And
 * when a batch went out whole but no answer came (the link dropped or the answer was too slow),
 * the service may already have it: the batch is dropped rather than sent again, since a listen
 * counted twice stays on the owner's profile while one lost goes unnoticed. That also ends the
 * flush, so a server that takes requests but never answers (a proxy in front of a hung one)
 * costs one batch each time sending is tried, never the whole queue. Anything that certainly
 * did not arrive, or that the service answered it failed to take, stays for later.
 *
 * Sending a batch and taking it off the queue happen together even when the playback service
 * goes away midway, and a batch is written down as out before it goes ([ListenQueue.out]), so
 * even a process killed before the answer came never sends it again: it is dropped at the next
 * start. A stopped flush ends between batches.
 *
 * A server that keeps turning listens away for a reason sending again would not fix (no such
 * call there, not allowed, or [MOST_DROPPED] single listens in a row turned down as malformed)
 * makes sending wait, keeping the rest of the queue, with a line on the scrobbling page; see
 * [ScrobbleSettings.stuck]. That bounds what a server of one's own with a stricter check can
 * throw away to a few listens each time the launcher starts.
 *
 * A refused token stops all sending, keeps the queue, and is shown on the scrobbling page until
 * a token is saved again. Nothing here is logged except the kind of an unexpected error.
 */
class ListenSender(
    private val settings: ScrobbleSettings,
    private val queue: ListenQueue,
    private val clientFor: (HttpUrl) -> ListenBrainzClient,
) {
    // One sending at a time, so the queue goes out in order and nothing is sent by two at once;
    // each round runs in the turn of the account's outbox ([ListenQueue.turn]) besides.
    private val sending = Mutex()

    // Single listens turned down as malformed in a row, and the account and token they were sent
    // with. Kept across flushes, so a server that fails in between cannot reset the count and
    // throw away a few more each time; only a batch taken, or another account or token, starts it
    // again. Touched only while [sending] is held.
    private var rejected = 0
    private var rejectedFor: Pair<ScrobbleAccount, String>? = null

    // The last flush ended on a batch that went out with no answer back. A connection merely
    // reported as there does not flush again then: a server that takes requests and never
    // answers would cost a second batch at once. Touched only while [sending] is held.
    private var unanswered = false

    // Playing-now reports go one at a time, so an older one cannot land after a newer one and
    // overwrite it on the profile; [turns] is the latest place in line, and a report whose place
    // is no longer the latest when its turn comes is dropped.
    private val announcing = Mutex()
    private val turns = AtomicLong()

    // Flushes asked for and not yet over, waiting for their turn included.
    private val flushing = MutableStateFlow(0)

    /** Whether a flush is under way or about to be, so nothing else need ask for one meanwhile. */
    val busy: Flow<Boolean> = flushing.map { it > 0 }

    /**
     * Keeps [listen] and sends whatever waits. Counted as flushing from before the listen is
     * kept, so the queue never shows a listen waiting with no flush coming for it.
     */
    suspend fun keep(listen: Listen) = whileFlushing {
        // Checked again here, together with the queue's own lock: a listen heard just as the
        // token was forgotten or scrobbling was switched off must not come back into the queue.
        queue.add(listen) { settings.on.value && settings.signedIn.value != null }
        sending.withLock { queue.turn { sendAll(it) } }
    }

    /**
     * A place in line for a playing-now report, taken in the order the reports are made (the
     * player's thread); every report given an earlier place is dropped from now on. Taken alone
     * when the player moves to something not reported, so nothing still waiting says an item
     * plays that no longer does.
     */
    fun nextTurn(): Long = turns.incrementAndGet()

    /**
     * Says [listen] is playing now, once, after any report still on its way, and only if [turn]
     * is still the latest by then; a failure is let go, as a later song will say it again.
     */
    suspend fun playingNow(listen: Listen, turn: Long = nextTurn()) = announcing.withLock {
        if (turn != turns.get()) return@withLock
        val (client, sentWith) = ready() ?: return@withLock
        val token = sentWith.second
        if (client.playingNow(token, listen) == Sent.Refused) settings.refuse(sentWith)
    }

    /** Sends whatever waits, until the queue is empty or sending stops working for now. */
    suspend fun flush() = whileFlushing { sending.withLock { queue.turn { sendAll(it) } } }

    /**
     * Sends whatever waits as the phone has a connection; [changed] is whether it is a new one
     * rather than the one already there being reported. After a batch that went with no answer
     * only a new one flushes again, or the next listen kept.
     */
    suspend fun flushOnConnection(changed: Boolean) = whileFlushing {
        sending.withLock { if (changed || !unanswered) queue.turn { sendAll(it) } }
    }

    private suspend fun whileFlushing(block: suspend () -> Unit) {
        flushing.update { it + 1 }
        try {
            block()
        } finally {
            flushing.update { it - 1 }
        }
    }

    // Sends, as [account] only, what waits for it: the account whose outbox the turn holds. The
    // token is read again each batch, and a batch goes only while it is still that account's.
    private suspend fun sendAll(account: ScrobbleAccount?) {
        unanswered = false
        if (account == null) return
        var most = ListenBrainzClient.MOST
        while (true) {
            currentCoroutineContext().ensureActive()
            val (client, sentWith) = ready() ?: return
            if (sentWith.first != account) return
            val token = sentWith.second
            if (rejectedFor != sentWith) {
                rejected = 0
                rejectedFor = sentWith
            }
            // Written down as out before it goes, so a process killed before the answer drops
            // it at the next start rather than sending it again.
            val batch = queue.out(most, account)
            if (batch.isEmpty()) return
            // Held to the call's own time limit, so a service going away waits for it at most that long.
            val sent = withContext(NonCancellable) {
                var settled = false
                try {
                    val answer = client.submit(token, batch)
                    settled = true
                    queue.settle(gone = answer == Sent.Accepted || answer == Sent.MaybeSent || (answer == Sent.Rejected && batch.size == 1))
                    answer
                } finally {
                    // A failure nobody foresaw on the way: the batch may have gone, so it is
                    // settled as gone rather than left out for something later to guess about.
                    if (!settled) queue.settle(gone = true)
                }
            }
            when (sent) {
                Sent.Accepted -> rejected = 0
                Sent.MaybeSent -> {
                    unanswered = true
                    return
                }
                Sent.Refused -> return settings.refuse(sentWith)
                Sent.NotSent -> return
                Sent.NotTaken -> return settings.stick(Stuck.NotTaken, sentWith)
                Sent.Rejected -> if (batch.size > 1) {
                    most = batch.size / 2
                } else if (++rejected >= MOST_DROPPED) {
                    // Saving the account again lets it try afresh.
                    rejected = 0
                    return settings.stick(Stuck.Malformed, sentWith)
                }
            }
            // After a batch that went through, back to full batches.
            if (batch.size == 1) most = ListenBrainzClient.MOST
        }
    }

    // The client to send with and the account and token it sends for, or null when nothing may
    // be sent: scrobbling off, no token, one the service refused, or a server turning listens away.
    private fun ready(): Pair<ListenBrainzClient, Pair<ScrobbleAccount, String>>? {
        if (!settings.on.value || settings.refused.value || settings.stuck.value != null) return null
        val credentials = settings.credentials() ?: return null
        val base = credentials.first.address.toHttpUrlOrNull() ?: return null
        return clientFor(base) to credentials
    }

    private companion object {
        /** Single listens turned down in a row before the server is taken to be turning all of them away. */
        const val MOST_DROPPED = 3
    }
}
