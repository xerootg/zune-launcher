package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.media.SourceTrouble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/*
 * The one way every network feature reads: one gate every request passes, one way of naming
 * what went wrong, and one store of saved answers with the one rule for when a saved answer
 * stands in for the server's.
 */

/** A request not made because the phone has no network: it never left, so it is safe to make again. */
class NoNetwork : IOException("no network")

/** A request to an internet service not made because the phone's network does not reach the internet now. */
class NoInternet : IOException("no internet")

/** A request not made because its server failed to answer moments ago: it never left either. */
class Resting : IOException("its server failed moments ago")

/** Whether [error], or what caused it, is a request held back because the phone's network does not reach. */
fun heldBack(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { it is NoNetwork || it is NoInternet }

/**
 * Whether [error] means the request certainly never left the phone: held back by the gate, a name
 * that could not be looked up, or a connection refused or with no route. A timeout or a dropped
 * connection may come after the request went out, so it never counts.
 */
fun neverLeft(error: Throwable): Boolean = generateSequence(error) { it.cause }.any {
    it is NoNetwork || it is NoInternet || it is Resting || it is UnknownHostException || it is ConnectException || it is NoRouteToHostException
}

/** A failure that already knows its kind of trouble, such as a server's error answer. */
interface Classified {
    val trouble: SourceTrouble
}

/**
 * What went wrong with a network call, named once for every feature: [SourceTrouble.Offline] when
 * the phone's network did not reach (nothing was tried), [SourceTrouble.Unreachable] when the
 * server did not answer, [SourceTrouble.Untrusted] for a certificate the phone will not accept,
 * [SourceTrouble.Failed] for an answer that could not be read. A refused sign-in is named where
 * the answer is read ([statusTrouble]).
 */
fun classify(error: Throwable): SourceTrouble = when {
    error is Classified -> error.trouble
    heldBack(error) -> SourceTrouble.Offline
    error is SSLPeerUnverifiedException -> SourceTrouble.Untrusted
    // A handshake also fails when https is pointed at a plain port; only a certificate the phone
    // will not accept is "not trusted".
    error is SSLHandshakeException && generateSequence(error.cause) { it.cause }.any { it is CertificateException || it is CertPathValidatorException } ->
        SourceTrouble.Untrusted
    error is SerializationException || error is IllegalArgumentException -> SourceTrouble.Failed
    error is IOException -> SourceTrouble.Unreachable
    else -> SourceTrouble.Failed
}

/** The trouble an error answer of [code] names: a refused sign-in, or any other error. */
fun statusTrouble(code: Int): SourceTrouble = if (code == 401) SourceTrouble.WrongSignIn else SourceTrouble.Failed

/** The only troubles a saved answer stands in for: the server could not be reached, for whatever reason. */
fun outOfReach(trouble: SourceTrouble) = trouble == SourceTrouble.Offline || trouble == SourceTrouble.Unreachable

/**
 * The one gate every request passes on its way out, whatever made it: the media servers, covers,
 * the notes and to-do services, the sign-ins, the catalogues and the update check.
 *
 * With no network a request fails at once ([NoNetwork]); with a local network only, a request
 * for a service on the internet fails at once too ([NoInternet]), while one to a server at home
 * still goes. A server that just failed to answer rests for [restMs]: every request to its host
 * fails at once ([Resting]) instead of each waiting out its own timeout, until it answers again,
 * the network changes or the owner asks again ([forgive]). At most [limit] requests are on their
 * way at once across the whole app, so a fling through covers cannot crowd out a list.
 *
 * Every refusal is thrown before the request is written, so a write held back may be sent again
 * later without any chance of having arrived twice ([neverLeft]).
 */
class Gate(
    /** The phone's network, which every request is held to. */
    val network: NetworkState,
    private val limit: Int = LIMIT,
    private val restMs: Long = REST_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val permits = Semaphore(limit, true)

    // When each host last failed to answer; guarded by itself.
    private val failedAt = HashMap<String, Long>()

    /** Throws when a request to [host] must not go now; see the class. */
    fun admit(host: String, needsInternet: Boolean) {
        reach(needsInternet)
        synchronized(failedAt) {
            val at = failedAt[host] ?: return
            if (clock() - at < restMs) throw Resting()
            failedAt.remove(host)
        }
    }

    /** Throws when the phone's network does not reach as far as asked. */
    fun reach(needsInternet: Boolean) {
        when (network.reach.value) {
            Reach.None -> throw NoNetwork()
            Reach.Local -> if (needsInternet) throw NoInternet()
            Reach.Internet -> Unit
        }
    }

    /** [host] answered: it rests no longer. */
    fun answered(host: String) {
        synchronized(failedAt) { failedAt.remove(host) }
    }

    /** A request to [host] failed with [error]; a server that did not answer starts resting. */
    fun failed(host: String, error: Throwable) {
        if (!unanswered(error)) return
        synchronized(failedAt) {
            // Only a fresh failure starts the rest; one refused for it does not lengthen it.
            val at = failedAt[host]
            if (at == null || clock() - at >= restMs) failedAt[host] = clock()
        }
    }

    /** Lets every resting server be asked again: the network changed, or the owner asked. */
    fun forgive() {
        synchronized(failedAt) { failedAt.clear() }
    }

    /** How many turns are taken now. */
    internal fun turnsTaken(): Int = limit - permits.availablePermits()

    /** Whether [host] is resting now. */
    fun resting(host: String): Boolean = synchronized(failedAt) { failedAt[host]?.let { clock() - it < restMs } == true }

    /**
     * The gate as OkHttp sees it, for every client built on the shared one. A request tagged
     * [NeedsInternet] is held to the internet as a client made [internetOnly] would be.
     */
    val interceptor: Interceptor = Interceptor { chain -> pass(chain, needsInternet = chain.request().tag(NeedsInternet::class.java) != null) }

    /**
     * Put first on a client for services only on the internet: it fails at once over a local
     * network only, and tags the request [NeedsInternet] so every check after it, the shared
     * gate's included, knows it needs the internet before it waits for a turn.
     */
    val internetOnly: Interceptor = Interceptor { chain ->
        reach(needsInternet = true)
        chain.proceed(chain.request().newBuilder().needsInternet().build())
    }

    private fun pass(chain: Interceptor.Chain, needsInternet: Boolean): Response {
        val host = chain.request().url.host
        admit(host, needsInternet)
        acquire(chain.call())
        try {
            // Asked again with the turn in hand: the network or the server may have gone while it waited.
            admit(host, needsInternet)
            val response = chain.proceed(chain.request())
            answered(host)
            return response
        } catch (e: IOException) {
            // A call given up by its caller says nothing of the server.
            if (!chain.call().isCanceled()) failed(host, e)
            throw e
        } finally {
            permits.release()
        }
    }

    // Waits for a turn, giving up as soon as the call is cancelled.
    private fun acquire(call: Call) {
        try {
            while (!permits.tryAcquire(WAIT_STEP_MS, TimeUnit.MILLISECONDS)) {
                if (call.isCanceled()) throw IOException("Canceled")
            }
        } catch (e: InterruptedException) {
            throw InterruptedIOException("interrupted waiting for a turn")
        }
    }

    /**
     * Runs [block], a request made without OkHttp to [host] (a sign-in that must not offer ALPN,
     * say), through the same gate: refused at once as any request would be, holding a turn, and
     * telling the gate how it went. The whole of it, the wait for a turn included, is held to
     * [withinMs]: past it, it fails as a [SocketTimeoutException]. A turn that did not come in
     * time says nothing of the server, so only a [block] that ran out of time has its host rest.
     */
    suspend fun <T> around(host: String, needsInternet: Boolean, withinMs: Long = Long.MAX_VALUE, block: suspend () -> T): T {
        val began = System.nanoTime()
        admit(host, needsInternet)
        // Waits on the permits themselves, so no turn is ever taken and then lost to a timeout.
        if (!runInterruptible(Dispatchers.IO) { permits.tryAcquire(withinMs, TimeUnit.MILLISECONDS) }) throw SocketTimeoutException("no turn in time")
        val left = if (withinMs == Long.MAX_VALUE) Long.MAX_VALUE else withinMs - (System.nanoTime() - began) / 1_000_000
        if (left <= 0) {
            permits.release()
            throw SocketTimeoutException("no time left after waiting for a turn")
        }
        try {
            admit(host, needsInternet)
            val answer = try {
                withTimeout(left) { block() }
            } catch (e: TimeoutCancellationException) {
                throw SocketTimeoutException("timed out")
            }
            return answer.also { answered(host) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            failed(host, e)
            throw e
        } finally {
            permits.release()
        }
    }

    // Whether [error] says the server did not answer at all, rather than answering badly or the
    // phone holding the request back.
    private fun unanswered(error: Throwable): Boolean {
        if (heldBack(error) || error is Resting) return false
        return generateSequence(error) { it.cause }.any {
            it is ConnectException || it is NoRouteToHostException || it is UnknownHostException || it is SocketTimeoutException
        } || (error is InterruptedIOException && error.message == "timeout")
    }

    companion object {
        /**
         * Requests on their way at once, across the whole app, until their answer begins: a turn
         * ends as the headers come, so a long body (a stream, a cover) does not hold one.
         */
        const val LIMIT = 8

        /** How long a server that did not answer rests. */
        const val REST_MS = 30_000L

        private const val WAIT_STEP_MS = 100L
    }
}

/**
 * [this] client for services only on the internet: it fails at once while only a local network
 * is there. Its check goes ahead of every interceptor already on the client, the shared gate
 * included, so a request that cannot go is never left waiting for a turn first.
 */
fun OkHttpClient.internetOnly(gate: Gate): OkHttpClient = newBuilder().apply { interceptors().add(0, gate.internetOnly) }.build()

/**
 * The tag on a request for a service only on the internet, made through a client that also
 * reaches the owner's own servers (a cover, say): the gate holds it back at once ([NoInternet])
 * while only a local network is there, as it does every request of an [internetOnly] client.
 */
object NeedsInternet

/** Tags the request as one for a service only on the internet; see [NeedsInternet]. */
fun Request.Builder.needsInternet(): Request.Builder = tag(NeedsInternet::class.java, NeedsInternet)

/**
 * Answers as last received, kept on the phone so a feature can show them while their server
 * cannot be reached: the phone offline, or the server down. Only answers that hold no sign-in
 * are kept. Each is kept with when it came, so a screen can say how old it is.
 *
 * [clear] and every write take one lock, and each write names the [generation] it was asked
 * under, so an answer still on its way when everything is let go (the account gone, or signed in
 * again elsewhere) can never bring a file back. Storage is only touched off the main thread.
 */
class SavedAnswers(
    private val files: HashedFiles,
    /** Where storage is touched. */
    val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** An answer as it was saved, and when it came. */
    class Saved(val bytes: ByteArray, val savedAt: Long) {
        val text: String get() = bytes.toString(Charsets.UTF_8)
    }

    private val lock = Any()

    @Volatile
    var generation = 0
        private set

    /** The answer saved under [key], or null. */
    fun read(key: String): Saved? {
        val bytes = files.read(key) ?: return null
        val newline = bytes.indexOf('\n'.code.toByte())
        if (newline <= 0) return null
        val savedAt = String(bytes, 0, newline, Charsets.US_ASCII).toLongOrNull() ?: return null
        return Saved(bytes.copyOfRange(newline + 1, bytes.size), savedAt)
    }

    /**
     * Saves [bytes] as the answer under [key], as it stood at [at] (by default now); nothing when
     * everything was let go since [asked], or when [still] says no. [still] is asked under the
     * same lock the write takes, so a caller's own check (no change told to the server since the
     * answer was asked for) cannot be overtaken between asking it and writing.
     */
    fun write(key: String, bytes: ByteArray, asked: Int = generation, at: Long = clock(), still: () -> Boolean = { true }) = synchronized(lock) {
        if (asked != generation || !still()) return@synchronized
        files.write(key, "$at\n".toByteArray(Charsets.US_ASCII) + bytes)
    }

    fun write(key: String, text: String, asked: Int = generation) = write(key, text.toByteArray(), asked)

    /** Lets the answer under [key] go. */
    fun remove(key: String) = synchronized(lock) { files.remove(key) }

    /** The time on this store's clock. */
    fun now(): Long = clock()

    /** Lets every answer go; none asked for before this is kept after. */
    fun clear() = synchronized(lock) {
        generation++
        files.clear()
    }

    companion object {
        /** How much room one account's saved answers take at most. */
        const val LIMIT_BYTES = 16L shl 20
    }
}

/**
 * How a read through [cacheFirst] was answered: [value]; when a saved answer stood in for the
 * server's, when it was saved ([savedAt]) and why ([trouble]); when a saved answer was shown
 * ahead of a refresh, when it was saved ([shownSaved]).
 */
class Read<T>(val value: T, val savedAt: Long? = null, val trouble: SourceTrouble? = null, val shownSaved: Long? = null)

/**
 * The one cache-first read. A saved answer for [key] that [parse] reads well is given at once
 * when [refreshLater] is given (and it was saved no earlier than [notBefore]), and the refresh
 * is handed to [refreshLater], with when the answer shown was saved, to run when it suits: it
 * fetches, saves, and says whether the answer changed. Otherwise the server is asked now and its answer saved; when it cannot be
 * reached ([outOfReach]), the saved answer stands in, with the trouble, and for any other
 * failure (a refused sign-in, an untrusted certificate, an answer that cannot be read) nothing
 * saved is shown: what failed is thrown. A [savedOnly] trouble answers only from what is saved,
 * asking nothing, for a server known to be out of reach this moment.
 *
 * What [fetch] brings is only saved once [parse] has read it, so a bad answer never replaces a
 * good one. The generation it is saved under is taken before anything else, the read of what
 * is saved included, so an answer asked for before a [SavedAnswers.clear] is never saved after
 * it. An answer is only saved while [current] holds: the caller says no once the server has
 * been told of a change since the answer was asked for, so an answer from before it is never
 * saved as new; that check is made under the store's lock, as the write is. An answer is saved
 * as it stood when it was asked for, so one asked before a change is never taken as newer
 * than the change. Storage is touched on [SavedAnswers.io].
 */
suspend fun <T> SavedAnswers.cacheFirst(
    key: String,
    fetch: suspend () -> ByteArray,
    parse: (ByteArray) -> T,
    notBefore: Long = Long.MIN_VALUE,
    savedOnly: SourceTrouble? = null,
    refreshLater: ((savedAt: Long, refresh: suspend () -> Boolean) -> Unit)? = null,
    current: () -> Boolean = { true },
): Read<T> {
    val asked = generation
    val saved = withContext(io) { read(key) }
    if (savedOnly != null) {
        val value = saved?.let { runCatching { parse(it.bytes) }.getOrNull() } ?: throw Unanswered(savedOnly)
        return Read(value, saved.savedAt, savedOnly)
    }
    if (refreshLater != null && saved != null && saved.savedAt >= notBefore) {
        val shown = runCatching { parse(saved.bytes) }
        if (shown.isSuccess) {
            refreshLater(saved.savedAt) {
                val began = now()
                val bytes = fetch()
                parse(bytes)
                withContext(io) { write(key, bytes, asked, at = began, still = current) }
                !bytes.contentEquals(saved.bytes)
            }
            return Read(shown.getOrThrow(), shownSaved = saved.savedAt)
        }
    }
    val began = now()
    val bytes = try {
        fetch()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val trouble = classify(e)
        if (!outOfReach(trouble)) throw e
        val standIn = saved?.let { runCatching { parse(it.bytes) }.getOrNull() } ?: throw e
        return Read(standIn, saved.savedAt, trouble)
    }
    val value = parse(bytes)
    withContext(io) { write(key, bytes, asked, at = began, still = current) }
    return Read(value)
}

/** Nothing saved to answer with while the server is out of reach for [trouble]. */
class Unanswered(override val trouble: SourceTrouble) : IOException("nothing saved to show"), Classified
