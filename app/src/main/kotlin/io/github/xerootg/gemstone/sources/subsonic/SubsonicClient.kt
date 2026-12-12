package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.sources.through
import io.github.xerootg.gemstone.net.classify
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A failed call. Its message names only the kind of trouble and the API's error code, never an
 * address, so it is safe to log. An error the API gave about the one thing asked for (a [code]
 * that is not about signing in) does not say the whole server is out of use. [status] is the
 * HTTP status when the server refused the call at that level rather than in the API's own words.
 */
internal class SubsonicException(trouble: SourceTrouble, val code: Int? = null, val status: Int? = null) :
    ServerException(trouble, aboutServer = code == null || trouble != SourceTrouble.Failed, "subsonic call failed: $trouble ${code ?: ""}")

/**
 * Builds and makes calls to one server's API. Every call has the shared client's timeouts and
 * is cancelled with the coroutine that made it, and every way it can fail comes out as a
 * [SubsonicException]. The answers to reads (the API's calls named get or search; the others
 * change something) are kept in [kept], when given, to stand in while the server cannot be reached.
 */
internal class SubsonicClient(private val http: OkHttpClient, val base: HttpUrl, val auth: SubsonicAuth?, val kept: SavedAnswers? = null) {
    /** The address of [endpoint] with [params]; [signed] adds the sign-in, which only the extension list may go without. */
    fun url(endpoint: String, params: List<Pair<String, String>> = emptyList(), signed: Boolean = true): HttpUrl {
        val builder = base.newBuilder().addPathSegment("rest").addPathSegment("$endpoint.view")
        if (signed) auth?.params()?.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        builder.addQueryParameter("v", API_VERSION)
        builder.addQueryParameter("c", CLIENT)
        builder.addQueryParameter("f", "json")
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    suspend fun get(endpoint: String, params: List<Pair<String, String>> = emptyList(), signed: Boolean = true): Response {
        val request = Request.Builder().url(url(endpoint, params, signed)).build()
        // Kept by the call and its own parameters, never the sign-in's, which change each call.
        val key = if (endpoint.startsWith("get") || endpoint.startsWith("search")) "$endpoint?" + params.joinToString("&") { "${it.first}=${it.second}" } else null
        return try {
            kept.through(key, {
                http.fetch(request) { reply ->
                    // Some servers, or a proxy in front of them, answer a bad sign-in with HTTP itself.
                    if (reply.code == 401 || reply.code == 403) throw SubsonicException(SourceTrouble.WrongSignIn)
                    if (!reply.isSuccessful) throw SubsonicException(SourceTrouble.Failed, status = reply.code)
                    reply.body?.string() ?: throw SubsonicException(SourceTrouble.Failed)
                }
            }) { text ->
                val response = json.decodeFromString(Envelope.serializer(), text).response
                if (response.status != "ok") {
                    val code = response.error?.code
                    throw SubsonicException(troubleForCode(code), code)
                }
                response
            }
        } catch (e: ServerException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SubsonicException(classify(e))
        }
    }

    companion object {
        /** The version of the Subsonic API this app was written against. */
        const val API_VERSION = "1.16.1"
        const val CLIENT = "gemstone"

        // Older servers send numeric ids without quotes; lenient reading takes them as text.
        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            explicitNulls = false
        }

        /**
         * The API's error codes: 40 wrong credentials, 41 and 42 refused method, 43 both a key
         * and a user, 44 bad key, 50 not allowed. Any other code is about the one question
         * asked (70, not found, say), not the server as a whole; see [ServerException.aboutServer].
         */
        fun troubleForCode(code: Int?): SourceTrouble = when (code) {
            40, 41, 42, 43, 44, 50 -> SourceTrouble.WrongSignIn
            else -> SourceTrouble.Failed
        }
    }
}
