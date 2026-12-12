package io.github.xerootg.gemstone.sources.gpodder

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.sources.sameServerOnly
import io.github.xerootg.gemstone.net.classify
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody

/** A failed call. Its message names the kind of trouble and the HTTP status only, never an address or a name. */
internal class GpodderException(trouble: SourceTrouble, val status: Int? = null) :
    ServerException(trouble, aboutServer = true, "gpodder call failed: $trouble ${status ?: ""}")

/**
 * Calls to one gpodder-compatible sync server, as the gpodder.net API version 2 describes them
 * (subscriptions, episode actions, devices and login), which self-hosted sync servers also
 * speak. Every call is signed with the user name and password (HTTP basic authentication), as
 * the API asks; the session cookie a login hands out is kept in memory for the life of this
 * client too, for servers that prefer it, and never stored. Calls have the shared client's
 * timeouts and fail only as a [GpodderException].
 */
internal class GpodderClient(http: OkHttpClient, val base: HttpUrl, val user: String, private val password: String, val device: String) {
    // Same server only: OkHttp adds the jar's cookies to every hop itself, and cookies ignore the
    // port, so a redirect followed to another server on this host would carry the session along.
    // No call here has a use for an answer from elsewhere anyway.
    private val http = http.newBuilder().cookieJar(SessionCookies()).build().sameServerOnly()

    /** Proves the user name and password, and starts a session where the server keeps them. */
    suspend fun login() = send<Unit>(post(listOf("auth", user, "login.json"), EMPTY), null)

    /** Ends the session on the server; the password still works afterwards, so this is only tidiness. */
    suspend fun logout() = send<Unit>(post(listOf("auth", user, "logout.json"), EMPTY), null)

    /** Names this device to the server, so its lists show which phone did what. */
    suspend fun nameDevice(caption: String) {
        val body = buildJsonObject {
            put("caption", caption)
            put("type", "mobile")
        }
        send<Unit>(post(listOf("devices", user, "$device.json"), body.toString().toRequestBody(JSON)), null)
    }

    suspend fun subscriptions(since: Long): SubscriptionChanges =
        send(get(listOf("subscriptions", user, "$device.json"), "since" to "$since"), SubscriptionChanges.serializer())

    suspend fun sendSubscriptions(add: Collection<String>, remove: Collection<String>): UploadReply {
        val body = buildJsonObject {
            putJsonArray("add") { add.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("remove") { remove.forEach { add(JsonPrimitive(it)) } }
        }
        return send(post(listOf("subscriptions", user, "$device.json"), body.toString().toRequestBody(JSON)), UploadReply.serializer())
    }

    /** Every episode action since [since], only the latest for each episode. */
    suspend fun actions(since: Long): ActionsReply =
        send(get(listOf("episodes", "$user.json"), "since" to "$since", "aggregated" to "true"), ActionsReply.serializer())

    suspend fun sendActions(actions: List<ActionOut>): UploadReply {
        val body = json.encodeToString(ListSerializer(ActionOut.serializer()), actions)
        return send(post(listOf("episodes", "$user.json"), body.toRequestBody(JSON)), UploadReply.serializer())
    }

    // An address under the API's own path; each segment is encoded whole, so a user name or
    // device id with a slash in it stays one segment.
    private fun url(segments: List<String>, vararg params: Pair<String, String>): HttpUrl {
        val builder = base.newBuilder().addPathSegment("api").addPathSegment("2")
        segments.forEach(builder::addPathSegment)
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build()
    }

    private fun get(segments: List<String>, vararg params: Pair<String, String>) = Request.Builder().url(url(segments, *params)).get()

    private fun post(segments: List<String>, body: RequestBody) = Request.Builder().url(url(segments)).post(body)

    private suspend fun <T> send(builder: Request.Builder, reader: KSerializer<T>?): T {
        val request = builder
            .header("Authorization", Credentials.basic(user, password, Charsets.UTF_8))
            .header("Accept", "application/json")
            .build()
        return try {
            http.fetch(request) { reply ->
                when {
                    reply.code == 401 || reply.code == 403 -> throw GpodderException(SourceTrouble.WrongSignIn, reply.code)
                    !reply.isSuccessful -> throw GpodderException(SourceTrouble.Failed, reply.code)
                }
                @Suppress("UNCHECKED_CAST")
                if (reader == null) return@fetch Unit as T
                json.decodeFromString(reader, bounded(reply.body ?: throw GpodderException(SourceTrouble.Failed)))
            }
        } catch (e: GpodderException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw GpodderException(classify(e))
        }
    }

    // The reply as text, refused when longer than any real one: a first round can bring a whole
    // history, but a broken or hostile server must not be able to fill the phone's memory.
    private fun bounded(body: ResponseBody): String {
        if (body.contentLength() > MOST_BYTES) throw GpodderException(SourceTrouble.Failed)
        val source = body.source()
        if (source.request(MOST_BYTES + 1)) throw GpodderException(SourceTrouble.Failed)
        return source.buffer.readUtf8()
    }

    /** Cookies for as long as this client lives, never written anywhere. */
    private class SessionCookies : CookieJar {
        private val kept = ArrayList<Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            kept.removeAll { old -> cookies.any { it.name == old.name && it.domain == old.domain && it.path == old.path } }
            kept += cookies
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            kept.removeAll { it.expiresAt < now }
            return kept.filter { it.matches(url) }
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val EMPTY = ByteArray(0).toRequestBody(null)

        /** The longest reply read: far above an account's whole history, far below what would hurt the phone. */
        const val MOST_BYTES = 16L * 1024 * 1024

        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }
    }
}
