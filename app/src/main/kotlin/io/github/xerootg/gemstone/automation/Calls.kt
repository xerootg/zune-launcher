package io.github.xerootg.gemstone.automation

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * The ways a call to another system can fail, as the rows name them. [NoNetwork] is the phone
 * having no network at all, said before anything is tried.
 */
enum class Failure { NoNetwork, Unreachable, TimedOut, Dropped, Untrusted, Refused, ServerError, Gone, Redirected, AskedAgain, Unexpected }

/**
 * A failed call. Its message names the kind of failure and the HTTP status only, never an
 * address, a header or a token, so it is safe to log.
 */
class ActionException(val failure: Failure, val status: Int? = null) : Exception("automation call failed: $failure ${status ?: ""}")

/**
 * What went wrong with a network call that threw: a timeout, a refused certificate, or no answer.
 *
 * For an action ([sent], a call made through [ActionHttp.send]) what matters is whether it may
 * have arrived. A failure before the connection was made (no such host, refused, no route, a
 * connect timeout, a failed handshake) means it never left, and the row may say so. Once the
 * request was on its way, a dropped connection or a timeout leaves the outcome unknown, and the
 * row must say that instead, or the owner taps again and a second action goes out.
 */
fun failureOf(error: Throwable, sent: Boolean = false): Failure {
    val chain = generateSequence(error) { it.cause }
    return when {
        error is ActionException -> error.failure
        chain.any { it is SentOnce } -> Failure.AskedAgain
        sent && chain.any { it is OnTheWay } -> if (chain.any { it is InterruptedIOException }) Failure.TimedOut else Failure.Dropped
        sent && error is IOException -> if (classify(error) == SourceTrouble.Untrusted) Failure.Untrusted else Failure.Unreachable
        // Read and call timeouts both arrive as this (a socket timeout is one too).
        error is InterruptedIOException -> Failure.TimedOut
        else -> when (classify(error)) {
            SourceTrouble.Untrusted -> Failure.Untrusted
            SourceTrouble.Unreachable, SourceTrouble.Offline -> Failure.Unreachable
            else -> Failure.Unexpected
        }
    }
}

/** The failure an HTTP status that is not a success stands for. */
fun failureOfStatus(status: Int): Failure = when (status) {
    in 300..399 -> Failure.Redirected
    404, 410 -> Failure.Gone
    in 400..499 -> Failure.Refused
    else -> Failure.ServerError
}

/**
 * The one line for a failed firing. When the action may have arrived (a timeout, a dropped
 * connection) the line says so first, so it survives a row cut short, since the action is never
 * sent again to find out. [refused] is the line for a refusal, which each provider words for
 * what it asked.
 */
fun fireLine(failure: Failure, status: Int?, refused: String = refusedLine(status)): String = when (failure) {
    Failure.NoNetwork -> NO_NETWORK
    Failure.Unreachable -> "cannot be reached: check the address and that the phone is online"
    Failure.TimedOut -> "may or may not have arrived: timed out"
    Failure.Dropped -> "may or may not have arrived: the connection dropped"
    Failure.Untrusted -> "the certificate is not trusted by this phone"
    Failure.Refused -> refused
    Failure.ServerError -> "the server failed" + (status?.let { ": ${statusWords(it)}" } ?: "")
    Failure.Gone -> "nothing is there: check the address"
    Failure.Redirected -> "redirected to another address, which is not followed"
    Failure.AskedAgain -> "may or may not have arrived: a resend was asked for, which is never done"
    Failure.Unexpected -> "the answer could not be read"
}

/** The line for a call not tried because the phone has no network at all. */
const val NO_NETWORK = "not tried: the phone has no network"

/** The plain refusal line, with the status in words. */
fun refusedLine(status: Int?): String = "refused" + (status?.let { ": ${statusWords(it)}" } ?: "")

/** An HTTP status as a row says it: the number and its usual words. */
fun statusWords(status: Int): String = STATUS_WORDS[status]?.let { "$status $it" } ?: "status $status"

private val STATUS_WORDS = mapOf(
    200 to "ok",
    201 to "created",
    202 to "accepted",
    204 to "no content",
    400 to "bad request",
    401 to "not signed in",
    403 to "forbidden",
    404 to "not found",
    405 to "method not allowed",
    409 to "conflict",
    410 to "gone",
    422 to "not accepted",
    429 to "too many requests",
    500 to "server error",
    502 to "bad gateway",
    503 to "unavailable",
    504 to "gateway timed out",
)

/**
 * The two clients for actions, made from the shared one so they keep its timeouts and
 * certificate checks. Neither follows redirects by itself: a redirect could carry a request to
 * another host. [read] may retry. [send] carries actions, so it can reach the network only once
 * per call: it never retries on a failed connection, the Retry-After of a 503 (on which OkHttp
 * would quietly send the request again) is taken off before OkHttp sees it, and should anything
 * still ask for a second attempt within the same call, that attempt fails instead of going out.
 *
 * [send] also keeps no idle connections. A kept connection the server has since closed fails
 * when it is next written to, and OkHttp checks a kept connection before a request only when the
 * request is not a GET; without a retry, a web hook tapped a minute later would then fail once
 * without being sent. Each action goes out on a fresh connection instead.
 */
class ActionHttp(base: OkHttpClient) {
    val read: OkHttpClient = base.newBuilder().followRedirects(false).followSslRedirects(false).build()
    val send: OkHttpClient = read.newBuilder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor(OnceOnly())
        .build()
}

/** A second attempt at the same action, stopped before it went out. */
class SentOnce : IOException("an action is never sent twice")

/** A failure after the connection was made and the request was on its way: it may have arrived. */
private class OnTheWay(cause: IOException) : IOException("an action failed after it was on its way", cause)

/**
 * Lets each call reach the network once. A network interceptor runs once per attempt, so a
 * second run for the same call is a resend, and it is stopped with an [IOException] before
 * anything is written. It runs only once the connection is made, so a failure inside it is
 * marked as [OnTheWay].
 */
private class OnceOnly : Interceptor {
    private val attempted: MutableMap<Call, Boolean> = Collections.synchronizedMap(WeakHashMap())

    override fun intercept(chain: Interceptor.Chain): Response {
        if (attempted.put(chain.call(), true) != null) throw SentOnce()
        val response = try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            throw OnTheWay(e)
        }
        return if (response.header("Retry-After") != null) response.newBuilder().removeHeader("Retry-After").build() else response
    }
}
