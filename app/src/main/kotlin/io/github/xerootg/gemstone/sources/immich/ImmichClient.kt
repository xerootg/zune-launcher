package io.github.xerootg.gemstone.sources.immich

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.failFast
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.sources.sameServerOnly
import io.github.xerootg.gemstone.sources.through
import io.github.xerootg.gemstone.net.classify
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/** A failed call. Its message names the kind of trouble and the HTTP status only, never an address or the key. */
internal class ImmichException(trouble: SourceTrouble, aboutServer: Boolean = true, val status: Int? = null) :
    ServerException(trouble, aboutServer, "immich call failed: $trouble ${status ?: ""}")

/**
 * Calls to one Immich server's REST API (API version 2 and later, the same paths and fields up to
 * the current 3.4 series), with the owner's API key in the `x-api-key` header. Every API call has
 * the shared client's timeouts; a file read by [open] has no limit on the whole call, only on each
 * read, as an original of tens of megabytes over a slow link outlasts twenty seconds. Every call
 * is cancelled with the coroutine that made it, follows redirects only on the same server so the
 * key never goes to another host, and fails only as an [ImmichException].
 *
 * Paths used: `GET /api/server/ping` (the address is an Immich server, asked without the key),
 * `GET /api/users/me` (the key works), `GET /api/albums`, `GET /api/timeline/buckets` and
 * `GET /api/timeline/bucket` (the months and what is in each, for the whole library or one album),
 * `GET /api/assets/<id>` (a picture's file name, for sharing), and as addresses for the loaders
 * `GET /api/assets/<id>/thumbnail?size=thumbnail|preview|fullsize`, `GET /api/assets/<id>/original`
 * and `GET /api/assets/<id>/video/playback`.
 */
internal class ImmichClient(http: OkHttpClient, val base: HttpUrl, private val key: String?, val kept: SavedAnswers? = null) {
    private val http = http.sameServerOnly()
    private val files = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(FILE_READ_SECONDS, TimeUnit.SECONDS).build().sameServerOnly()

    /** The address of [path] under the server's API, with [params]. Carries no key. */
    fun url(path: String, params: List<Pair<String, String>> = emptyList()): HttpUrl =
        base.newBuilder().addPathSegment("api").addPathSegments(path).apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    /** The header the loaders send with an address from [url]; empty while signed out. */
    fun headers(): Map<String, String> = key?.let { mapOf(KEY_HEADER to it) }.orEmpty()

    /** A read; its answer is kept, when [kept] is given, to stand in while the server cannot be reached. */
    suspend fun <T> get(path: String, params: List<Pair<String, String>>, reader: KSerializer<T>, withKey: Boolean = true): T = try {
        // Kept by the call and its parameters; the key goes in a header, never here.
        kept.through("$path?" + params.joinToString("&") { "${it.first}=${it.second}" }, {
            call(http, url(path, params), withKey, wantsJson = true) { reply -> reply.body?.string() ?: throw ImmichException(SourceTrouble.Failed) }
        }) { text -> json.decodeFromString(reader, text) }
    } catch (e: ServerException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ImmichException(classify(e))
    }

    /**
     * Opens [url] and hands the successful answer to [read], on the IO dispatcher; for the files
     * themselves, which are read as a stream rather than as text, for as long as the bytes keep coming.
     */
    suspend fun <T> open(url: HttpUrl, read: (Response) -> T): T {
        failFast()
        return call(files, url, withKey = true, wantsJson = false, read)
    }

    // Only a call that wants JSON says so: a file is asked for as whatever kind it is.
    private suspend fun <T> call(client: OkHttpClient, url: HttpUrl, withKey: Boolean, wantsJson: Boolean, read: (Response) -> T): T {
        if (withKey && key == null) throw ImmichException(SourceTrouble.SignedOut)
        val request = Request.Builder().url(url).apply {
            if (withKey) headers().forEach { (k, v) -> header(k, v) }
            if (wantsJson) header("Accept", "application/json")
        }.build()
        return try {
            client.fetch(request) { reply ->
                when (reply.code) {
                    // 403 is a key without the permission a call needs, which the owner fixes the same way.
                    401, 403 -> throw ImmichException(SourceTrouble.WrongSignIn, status = reply.code)
                    // About the one thing asked for, not the server.
                    400, 404 -> throw ImmichException(SourceTrouble.Failed, aboutServer = false, status = reply.code)
                }
                if (!reply.isSuccessful) throw ImmichException(SourceTrouble.Failed, status = reply.code)
                read(reply)
            }
        } catch (e: ImmichException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ImmichException(classify(e))
        }
    }

    companion object {
        const val KEY_HEADER = "x-api-key"

        /** How long a file being read may go without a byte before the read gives up. */
        const val FILE_READ_SECONDS = 30L

        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }
    }
}
