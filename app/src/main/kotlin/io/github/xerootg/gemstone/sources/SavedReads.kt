package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.net.Unanswered
import io.github.xerootg.gemstone.net.cacheFirst
import io.github.xerootg.gemstone.net.outOfReach
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carried by a server call made through [ServerCalls]: [keptOnly] is the failure the server last
 * gave while calls still fail at once for it, so a call then answers only from what is saved and
 * goes nowhere; [savedAt] and [trouble] say a saved answer stood in, and why. A saved answer from
 * before [changedAt], when the server was last told of a change, may lack it, so it is not shown
 * ahead of the server's. [owed] are the refreshes still due for saved answers shown at once; none
 * is owed while [settled], the server's answer having just been fetched and saved. [current] says
 * whether the server has not been told of a change since the call began; an answer fetched for a
 * call no longer current is not saved.
 */
class KeptWatch(
    val keptOnly: ServerException?,
    val changedAt: Long = 0,
    val settled: Boolean = false,
    val current: () -> Boolean = { true },
) : AbstractCoroutineContextElement(KeptWatch) {
    companion object Key : CoroutineContext.Key<KeptWatch>

    /** A refresh due for a saved answer saved at [savedAt] that was shown in its place: true when the server's answer differs. */
    class Owed(val savedAt: Long, val fetch: suspend () -> Boolean)

    private val _owed = ArrayList<Owed>()

    val owed: List<Owed> get() = synchronized(this) { _owed.toList() }

    /** A saved answer saved at [savedAt] was shown at once; [fetch] brings the server's own, later. */
    fun owe(savedAt: Long, fetch: suspend () -> Boolean) = synchronized(this) { _owed += Owed(savedAt, fetch) }

    @Volatile
    var savedAt: Long? = null
        private set

    @Volatile
    var trouble: SourceTrouble? = null
        private set

    /** A saved answer saved at [at] stood in for one the server could not give, for [why]. */
    fun served(at: Long, why: SourceTrouble) = synchronized(this) {
        savedAt = savedAt?.let { minOf(it, at) } ?: at
        trouble = why
    }
}

/**
 * Carried by reads that decide a write (whether a rating is already as asked, say): they are
 * always asked of the server, never answered from what was saved, so a write is never skipped
 * on the strength of an old answer. Out of reach, they fail, and the write waits.
 */
object AskServer : AbstractCoroutineContextElement(AskServer.Key) {
    object Key : CoroutineContext.Key<AskServer>
}

/** Fails at once, without asking the server, while calls to it fail at once; for calls whose answers are never saved. */
suspend fun failFast() {
    currentCoroutineContext()[KeptWatch]?.keptOnly?.let { throw it }
}

/**
 * A media server's read of the call [key] (null for one never saved), through the one
 * cache-first read ([cacheFirst]): fetched with [fetch] and read with [parse]. Made through
 * [ServerCalls], a call with a saved answer is given that at once, and the refresh is owed to the
 * call's [KeptWatch], which has it made afterwards. When the server cannot be reached the answer
 * saved last time stands in, and the call's [KeptWatch] is told; while calls to the server fail
 * at once, only what is saved is read and nothing is fetched. A failure of any other kind (a
 * refused sign-in, an untrusted certificate, an answer that cannot be read) is thrown as it came,
 * for the client to name, and is never covered by a saved answer; one in a refresh made later is
 * named by [ServerCalls] the same way.
 */
suspend fun <T> SavedAnswers?.through(key: String?, fetch: suspend () -> String, parse: (String) -> T): T {
    val watch = currentCoroutineContext()[KeptWatch]
    val keptOnly = watch?.keptOnly
    // A refused sign-in, an untrusted certificate or an error answer is no reason to show what was saved.
    if (keptOnly != null && (this == null || key == null || !outOfReach(keptOnly.trouble))) throw keptOnly
    if (this == null || key == null || currentCoroutineContext()[AskServer.Key] != null) {
        if (keptOnly != null) throw keptOnly
        return parse(fetch())
    }
    val answer = try {
        cacheFirst(
            key,
            fetch = { fetch().toByteArray() },
            parse = { parse(it.toString(Charsets.UTF_8)) },
            notBefore = watch?.changedAt ?: Long.MIN_VALUE,
            savedOnly = keptOnly?.trouble,
            // Shown at once only for a call made through [ServerCalls]; once just settled, nothing more is owed.
            refreshLater = watch?.let { w -> { savedAt, refresh -> if (!w.settled) w.owe(savedAt, refresh) } },
            current = watch?.current ?: { true },
        )
    } catch (e: Unanswered) {
        throw keptOnly ?: e
    }
    answer.savedAt?.let { at -> answer.trouble?.let { watch?.served(at, it) } }
    return answer.value
}
