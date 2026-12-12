package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.Classified
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.net.outOfReach
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * A failed server call, as the screens will describe it. [aboutServer] says the whole server
 * cannot be used now (no answer, an untrusted certificate, a refused sign-in, an answer that is
 * not its API); an error about the one thing asked for is not. The message names only the kind
 * of trouble, never an address, so it is safe to log; [cause] is what failed beneath, kept so the
 * outbox can tell a request that never left ([io.github.xerootg.gemstone.net.neverLeft]), and never logged.
 */
open class ServerException(override val trouble: SourceTrouble, val aboutServer: Boolean, message: String, cause: Throwable? = null) :
    Exception(message, cause), Classified

/**
 * How one server source is doing, shared by every kind of server: its access and revision for
 * the screens, recent answers kept for a few minutes so the rows of a list asking for the same
 * thing do not each ask the server, and the rules for trouble.
 *
 * A call failing in a way that says the server cannot be used puts the source in trouble; an
 * error about one item only empties that answer. The trouble ends when one of the calls that
 * failed answers again, or on [refresh] or [retry], and only then are screens told to ask
 * again: other calls succeeding meanwhile say nothing about the server as a whole, and treating
 * them as recovery would reload every list each time a row loads on a flaky link. For
 * [FAIL_FAST_MS] after a call says the server cannot be used, every call that would go to the
 * server fails at once the same way instead, and the app coming back does not ask it again
 * either, so a server out of reach (the phone away from home, say) does not make each list wait
 * out a timeout before the phone's own content shows; answers kept from before still serve, and
 * [retry] asks at once. [onAskAgain] lets the source drop what it worked out from old answers.
 *
 * A source whose client keeps its answers on the phone ([io.github.xerootg.gemstone.net.SavedAnswers], [keeps]) has a call the
 * server could not take answered from what was kept instead; the source is then in trouble all
 * the same, its access saying since when the answers shown were saved, and while calls fail at
 * once only what is kept is read: every call such a client makes checks [KeptWatch] first. Answers from what is kept are not kept again in memory, so the server is asked anew
 * as soon as calls go out again. While the server is not known to be in trouble, a call with a
 * kept answer is given that at once and the server is asked afterwards, in the background: an
 * answer that differs, or the end of a trouble, has screens ask again; a failure puts the source
 * in trouble as if the call itself had failed. [close] stops those.
 */
class ServerCalls(
    private val signedIn: Boolean,
    private val ready: SourceAccess,
    private val clock: () -> Long,
    private val keeps: Boolean = false,
    /** Where the fetches owed for kept answers shown at once run. */
    owedOn: CoroutineDispatcher = Dispatchers.IO,
    private val onAskAgain: () -> Unit = {},
) {
    private val _access = MutableStateFlow(if (signedIn) ready else SourceAccess(false, false, trouble = SourceTrouble.SignedOut))
    val access: StateFlow<SourceAccess> = _access

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    private class Recent(val at: Long, val answer: Any)

    // Recent answers by call, least used dropped first; side answers are kept apart, so that a
    // long listening session asking about each song's artist does not push the lists' answers
    // out, and so are the marketplace's, so that browsing its shelves does not either. All
    // guarded by [recent].
    private val recent = recentStore(RECENT)
    private val sideRecent = recentStore(SIDE_RECENT)
    private val marketRecent = recentStore(MARKET_RECENT)

    // Side calls that failed lately, by call, so that the callers queued behind one fail with
    // it instead of each waiting out its own timeout. Guarded by [recent].
    private val sideFailed = HashMap<String, Pair<Long, ServerException>>()

    // When each call's owed fetch last brought the server's answer, now kept; a call asked again
    // soon after shows that without owing another, so an answer that differs each time it is
    // asked cannot keep the screens asking. Guarded by [recent].
    private val settledAt = HashMap<String, Long>()

    // The calls whose failure put the source in trouble, and when and how the server last
    // failed; all guarded by [failing].
    private val failing = HashSet<String>()
    private var failedAt = 0L
    private var failure: ServerException? = null

    // When the oldest kept answer shown since the trouble began was saved; guarded by [failing].
    private var keptAt: Long? = null

    @Volatile
    private var askedAt = clock()

    // When the server was last told of a change: kept answers from before it are not shown ahead of its own.
    @Volatile
    private var changedAt = 0L

    // How many times the server has been told of a change; a call or refresh begun under an
    // earlier count keeps nothing it brings, as its answer may be from before the change.
    @Volatile
    private var changes = 0

    // The fetches owed for kept answers shown at once; a couple at a time, so a server that has
    // gone is found out by the first and the rest are not sent after it.
    private val background = CoroutineScope(SupervisorJob() + owedOn)
    private val owing = Semaphore(OWING)

    /**
     * Asks everything again when the server was in trouble, or when what was asked is getting
     * old: the app coming back is when the owner may have fixed the server or added to it. A
     * server that failed only moments ago is left alone; asking it straight away would only make
     * the lists wait for it again.
     */
    fun refresh() {
        if (!signedIn) return
        val now = clock()
        if (_access.value.trouble != null) {
            if (synchronized(failing) { now - failedAt < FAIL_FAST_MS }) return
        } else if (now - askedAt <= STALE_MS) {
            return
        }
        forgetAnswers()
        askAgain()
    }

    /**
     * Asks the server again at once when it is in trouble, and lets side calls that failed lately
     * go out again: the owner tapped a line saying something could not be read.
     */
    fun retry() {
        synchronized(recent) { sideFailed.clear() }
        if (signedIn && _access.value.trouble != null) askAgain()
    }

    /** Drops every kept answer and tells screens to ask again: what the server holds has changed. */
    fun changed() {
        changedAt = clock()
        changes++
        forgetAnswers()
        _revision.update { it + 1 }
    }

    /** Stops the fetches still owed: the source is no longer listed. */
    fun close() = background.cancel()

    /** How the server last failed, while calls still fail at once for it; null otherwise. */
    fun recentFailure(): ServerException? = synchronized(failing) { failure?.takeIf { clock() - failedAt < FAIL_FAST_MS } }

    // Where an answer of a call of that kind is kept in memory; under [recent].
    private fun storeOf(side: Boolean, market: Boolean) = when {
        side -> sideRecent
        market -> marketRecent
        else -> recent
    }

    private fun forgetAnswers() = synchronized(recent) {
        recent.clear()
        sideRecent.clear()
        marketRecent.clear()
        sideFailed.clear()
        settledAt.clear()
    }

    // Asked afresh, the server shows whether it is still in trouble.
    private fun askAgain() {
        synchronized(failing) {
            failing.clear()
            failure = null
            keptAt = null
            _access.value = ready
        }
        onAskAgain()
        askedAt = clock()
        _revision.update { it + 1 }
    }

    /**
     * The answer to the call named [key], kept for a few minutes, or asked of the server with
     * [ask] and kept. Fails at once while the server is known to be out of use.
     *
     * A [side] call is for a feature the lists do not need: its failing never puts the source
     * in trouble or starts the wait, since a call the server is slow at or does not offer says
     * nothing about whether the lists can load. Its answering ends a trouble only when its call
     * is one of those whose failure began it. A side call that failed fails again at once for
     * [SIDE_FAIL_MS], so a slow server is not asked the same thing by each caller in turn.
     *
     * A [market] call is the marketplace reading the server: it counts as the lists' calls do,
     * but its answer is kept apart from theirs. Any kept answer serves any call of the same key.
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <R : Any> call(key: String, side: Boolean = false, market: Boolean = false, ask: suspend () -> R): R {
        val now = clock()
        synchronized(recent) {
            // Each store is checked for a fresh answer, so one that has run out cannot hide another's.
            val kept = listOf(recent[key], sideRecent[key], marketRecent[key]).firstOrNull { it != null && now - it.at < RECENT_MS }
            kept?.let { return it.answer as R }
            if (side) sideFailed[key]?.takeIf { now - it.first < SIDE_FAIL_MS }?.let { throw it.second }
        }
        // While calls fail at once, only what the client kept may answer; nothing goes out.
        val failingNow = recentFailure()
        if (failingNow != null && !keeps) throw failingNow
        val settled = synchronized(recent) { settledAt[key]?.let { now - it < RECENT_MS } == true }
        val change = changes
        val current = { changes == change }
        val watch = KeptWatch(failingNow, changedAt, settled, current)
        val answer = try {
            withContext(watch) { ask() }
        } catch (e: ServerException) {
            // The failure already known, given again: nothing new was learned of the server.
            if (failingNow != null && e === failingNow) throw e
            // Begun before the server was told of a change: overtaken, it changes nothing shared.
            if (!current()) throw e
            if (side) synchronized(recent) { sideFailed[key] = clock() to e }
            if (e.aboutServer && !side) failedWith(key, e)
            throw e
        }
        val savedAt = watch.savedAt
        val trouble = watch.trouble
        if (savedAt != null && trouble != null) {
            if (!side && current()) servedKept(key, trouble, savedAt, failingNow == null)
            return answer
        }
        // Overtaken by a change: given, but neither kept nor refreshed.
        if (!current()) return answer
        val owed = watch.owed
        if (owed.isNotEmpty()) {
            // Kept in memory while the server is asked, so the other rows asking the same do not each ask it.
            synchronized(recent) { if (current()) storeOf(side, market)[key] = Recent(now, answer) }
            background.launch { settle(key, side, market, owed, current) }
            return answer
        }
        synchronized(recent) {
            // An answer begun before the server was told of a change is given, but not kept.
            if (current()) storeOf(side, market)[key] = Recent(now, answer)
            sideFailed.remove(key)
        }
        // One of the calls that failed answering is the end of the trouble; lists shown empty
        // meanwhile are asked again, once.
        val over = synchronized(failing) {
            failing.remove(key).also {
                if (it) {
                    failing.clear()
                    failure = null
                    keptAt = null
                    _access.value = ready
                }
            }
        }
        if (over) _revision.update { it + 1 }
        return answer
    }

    // A kept answer stood in for the call [key], saved at [savedAt], for [trouble]: the source is in
    // trouble as if the call had failed, its access saying how old what shows is. A call that
    // [fresh]ly failed starts the time calls fail at once; one made in it leaves that time as it is.
    private fun servedKept(key: String, trouble: SourceTrouble, savedAt: Long, fresh: Boolean) = synchronized(failing) {
        failing += key
        if (fresh || failure == null) {
            failure = ServerException(trouble, aboutServer = true, "answered from what was kept")
            failedAt = clock()
        }
        keptAt = keptAt?.let { minOf(it, savedAt) } ?: savedAt
        _access.value = SourceAccess(audio = false, video = false, trouble = trouble, keptAt = keptAt)
    }

    // The call [key] failed with [failure], saying the server cannot be used: the source is in
    // trouble. Out of reach, what was kept goes on standing in, saying how old it is. A refused
    // sign-in, an untrusted certificate or a bad answer is not covered by what was kept: the
    // access no longer says anything was kept, and every answer kept in memory goes too, so no
    // other list is given one from before without asking; only while the server is out of reach
    // do answers kept from before still serve.
    private fun failedWith(key: String, failure: ServerException) {
        val reach = outOfReach(failure.trouble)
        if (!reach) synchronized(recent) {
            recent.clear()
            sideRecent.clear()
            marketRecent.clear()
            // No list counts as just settled: asked again, each goes back to the server.
            settledAt.clear()
        }
        synchronized(failing) {
            failing += key
            this.failure = failure
            failedAt = clock()
            if (!reach) keptAt = null
            _access.value = SourceAccess(audio = false, video = false, trouble = failure.trouble, keptAt = keptAt)
        }
    }

    // Asks the server for the answers [owed] to the call [key], shown from what was kept. Begun
    // before the server was told of a change ([current] no longer holding), what it brings is
    // dropped: the change already had every screen ask again.
    private suspend fun settle(key: String, side: Boolean, market: Boolean, owed: List<KeptWatch.Owed>, current: () -> Boolean) = owing.withPermit {
        // Found out of reach meanwhile: what is kept goes on standing in, saying so, the next time it is asked for.
        if (recentFailure() != null) {
            synchronized(recent) { storeOf(side, market).remove(key) }
            return@withPermit
        }
        var differs = false
        try {
            for (one in owed) if (one.fetch()) differs = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Begun before a change: its failure is about an ask already overtaken, and must not
            // undo a newer read's answer or put the source back in trouble.
            if (!current()) return@withPermit
            synchronized(recent) { storeOf(side, market).remove(key) }
            // Named as a call made now would be: an answer that cannot be read is the server's fault too.
            val failure = e as? ServerException ?: ServerException(classify(e), aboutServer = true, "the answer could not be read")
            if (side || !failure.aboutServer) return@withPermit
            if (outOfReach(failure.trouble)) {
                // Out of reach, the saved answers go on standing in, saying how old they are.
                servedKept(key, failure.trouble, owed.minOf { it.savedAt }, fresh = true)
            } else {
                // The source says what it is, and the screens ask again, to be told that rather
                // than go on showing the saved list.
                failedWith(key, failure)
                _revision.update { it + 1 }
            }
            return@withPermit
        }
        if (!current()) return@withPermit
        val over = synchronized(failing) {
            failing.remove(key).also {
                if (it) {
                    failing.clear()
                    failure = null
                    keptAt = null
                    _access.value = ready
                }
            }
        }
        synchronized(recent) {
            settledAt[key] = clock()
            if (differs) {
                recent.remove(key)
                sideRecent.remove(key)
                marketRecent.remove(key)
            }
        }
        if (differs || over) _revision.update { it + 1 }
    }

    /** Runs a call, turning a failure into [empty]; [call] has already said why, where it matters. */
    suspend fun <T> guard(empty: T, warn: (String) -> Unit, block: suspend () -> T): T {
        if (!signedIn) return empty
        return try {
            block()
        } catch (e: ServerException) {
            warn(e.message.orEmpty())
            empty
        }
    }

    companion object {
        const val RECENT = 64
        const val SIDE_RECENT = 16
        const val MARKET_RECENT = 32
        const val SIDE_FAIL_MS = 30 * 1000L
        const val RECENT_MS = 5 * 60 * 1000L
        const val STALE_MS = 15 * 60 * 1000L
        const val FAIL_FAST_MS = 60 * 1000L
        const val OWING = 2

        private fun recentStore(limit: Int) = object : LinkedHashMap<String, Recent>(limit, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Recent>?) = size > limit
        }
    }
}
