package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.net.classify
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** How this player names itself in every listen. */
data class ClientInfo(val name: String, val version: String)

/** What became of a request carrying listens. */
enum class Sent {
    /** The service answered that it took them. */
    Accepted,

    /** The service turned the token down. */
    Refused,

    /** The service turned the listens down as malformed: sending them again would not help. */
    Rejected,

    /** They certainly did not arrive, or the service answered that it failed: send them again later. */
    NotSent,

    /** The service answered that it does not take listens here (no such call, not allowed, too large): wait for the owner. */
    NotTaken,

    /** They went out whole but no answer came: the service may or may not have them. */
    MaybeSent,
}

/** What the service said of a token. */
sealed interface TokenCheck {
    data class Valid(val user: String) : TokenCheck

    data object Invalid : TokenCheck

    data class Trouble(val trouble: SourceTrouble) : TokenCheck
}

/**
 * ListenBrainz's API (version 1) at [base], its root: the public service or a server of one's
 * own that answers the same calls. Two calls are used:
 *
 * - `GET 1/validate-token`, which answers `valid` and the `user_name` the token belongs to;
 * - `POST 1/submit-listens`, with `listen_type` `playing_now` (one listen, no time), `single`
 *   (one listen) or `import` (several), each listen a `listened_at` time and `track_metadata`:
 *   `artist_name`, `track_name`, `release_name` when known, and in `additional_info` the
 *   `duration_ms` when known and this player's name as `media_player` and `submission_client`,
 *   with its `submission_client_version`. Fields not known are left out.
 *
 * The token goes only in the `Authorization` header, never in an address, so no error message
 * or log line can carry it.
 *
 * Neither call follows a redirect. A sent batch answered with one would be fetched again as a
 * plain request without its listens, and whatever page that lands on (a sign-in page in front
 * of a server of one's own, a hotel network's welcome page) would answer as if it took them. So
 * an answer is only ever the server's own, and a token is only saved for an address that takes
 * listens itself.
 */
class ListenBrainzClient(http: OkHttpClient, private val base: HttpUrl, private val client: ClientInfo) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    suspend fun validate(token: String): TokenCheck {
        return try {
            // Built inside the try: OkHttp refuses a header with a character it cannot send.
            val request = Request.Builder().url(endpoint("validate-token")).header(AUTH, "Token $token").build()
            http.fetch(request) { response ->
                val body = response.body?.string().orEmpty()
                when {
                    // Older servers say no with 200 and valid false, others with 401; a missing token is 400.
                    response.code == 401 || response.code == 400 -> TokenCheck.Invalid
                    !response.isSuccessful -> TokenCheck.Trouble(SourceTrouble.Failed)
                    else -> readCheck(body)
                }
            }
        } catch (e: IOException) {
            TokenCheck.Trouble(classify(e))
        } catch (e: IllegalArgumentException) {
            TokenCheck.Invalid
        }
    }

    /** Says what is playing now; the service keeps it only for a while, and only the answer matters. */
    suspend fun playingNow(token: String, listen: Listen): Sent = submit(token, PLAYING_NOW, listOf(listen.copy(listenedAt = null)))

    /** Sends [listens], heard in that order; at most [MOST] at a time. */
    suspend fun submit(token: String, listens: List<Listen>): Sent = submit(token, if (listens.size == 1) SINGLE else IMPORT, listens)

    private suspend fun submit(token: String, type: String, listens: List<Listen>): Sent {
        require(listens.size in 1..MOST)
        val text = payload(type, listens, client).toString()
        // Whether the request went out whole, so a failure after it is known to be ambiguous. On
        // a fresh connection every time: one kept from an earlier call may have been closed by
        // the server meanwhile, and a request written into it would look sent when it never was.
        val whole = AtomicBoolean(false)
        val watching = http.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).eventListener(
            object : EventListener() {
                override fun requestBodyEnd(call: Call, byteCount: Long) {
                    whole.set(true)
                }
            },
        ).build()
        return try {
            val request = Request.Builder().url(endpoint("submit-listens")).header(AUTH, "Token $token").post(OneShot(text)).build()
            watching.fetch(request) { response ->
                when {
                    response.isSuccessful -> Sent.Accepted
                    // A redirect: the listens never reached the server's own call.
                    response.isRedirect -> Sent.NotSent
                    response.code == 401 -> Sent.Refused
                    response.code == 400 -> Sent.Rejected
                    // A wrong path on a server of one's own, or a call it does not allow: trying
                    // again unchanged would never work.
                    response.code in NOT_TAKEN -> Sent.NotTaken
                    // A proxy in front that gave up waiting: the server behind it had the listens
                    // and may have kept them. (A 502 means the proxy could not reach it at all,
                    // so that one is sent again, like any other failure.)
                    response.code == GATEWAY_TIMEOUT -> Sent.MaybeSent
                    // Too many requests, or the service failing: it said so, so it did not take them.
                    else -> Sent.NotSent
                }
            }
        } catch (e: IOException) {
            if (whole.get()) Sent.MaybeSent else Sent.NotSent
        } catch (e: IllegalArgumentException) {
            // A token OkHttp cannot put in a header: the service could never take it.
            Sent.Refused
        }
    }

    private fun endpoint(call: String): HttpUrl = base.newBuilder().addPathSegment("1").addPathSegment(call).build()

    // Sent once only: OkHttp otherwise sends a request again by itself when a reused connection
    // fails, which could deliver the same listens twice.
    private class OneShot(private val text: String) : RequestBody() {
        override fun contentType() = JSON_TYPE

        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            sink.writeUtf8(text)
        }
    }

    companion object {
        /** The most listens sent in one request: a slow link still carries it well inside the call's time limit. */
        const val MOST = 50
        const val PLAYING_NOW = "playing_now"
        const val SINGLE = "single"
        const val IMPORT = "import"
        private const val AUTH = "Authorization"
        private val NOT_TAKEN = setOf(403, 404, 405, 413)
        private const val GATEWAY_TIMEOUT = 504
        private val JSON_TYPE = "application/json".toMediaType()
        // Some servers end the answer to a refused token with a stray comma.
        @OptIn(ExperimentalSerializationApi::class)
        private val lenient = Json {
            ignoreUnknownKeys = true
            isLenient = true
            allowTrailingComma = true
        }

        /** The request body for [listens] of [type], in the API's format. */
        fun payload(type: String, listens: List<Listen>, client: ClientInfo): JsonObject = buildJsonObject {
            put("listen_type", type)
            put(
                "payload",
                buildJsonArray {
                    for (listen in listens) {
                        add(
                            buildJsonObject {
                                if (type != PLAYING_NOW) listen.listenedAt?.let { put("listened_at", it) }
                                putJsonObject("track_metadata") {
                                    put("artist_name", listen.artist)
                                    put("track_name", listen.track)
                                    listen.album?.let { put("release_name", it) }
                                    putJsonObject("additional_info") {
                                        listen.durationMs?.let { put("duration_ms", it) }
                                        put("media_player", client.name)
                                        put("submission_client", client.name)
                                        put("submission_client_version", client.version)
                                    }
                                }
                            },
                        )
                    }
                },
            )
        }

        internal fun readCheck(body: String): TokenCheck = try {
            val answer = lenient.parseToJsonElement(body).jsonObject
            val user = answer["user_name"]?.jsonPrimitive?.contentOrNull
            if (answer["valid"]?.jsonPrimitive?.booleanOrNull == true && !user.isNullOrEmpty()) TokenCheck.Valid(user) else TokenCheck.Invalid
        } catch (e: Exception) {
            // Not the API's answer at all: the address is not a ListenBrainz server.
            TokenCheck.Trouble(SourceTrouble.Failed)
        }
    }
}
