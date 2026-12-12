package io.github.xerootg.gemstone.sources.audiobookshelf

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.failFast
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.sources.through
import io.github.xerootg.gemstone.net.classify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A failed call. Its message names the kind of trouble and the HTTP status only, never an address. */
internal class AbsException(trouble: SourceTrouble, aboutServer: Boolean = true, val status: Int? = null, cause: Throwable? = null) :
    ServerException(trouble, aboutServer, "audiobookshelf call failed: $trouble ${status ?: ""}", cause)

/**
 * Builds and makes calls to one Audiobookshelf server. Every call has the shared client's
 * timeouts and is cancelled with the coroutine that made it, carries the token as a bearer
 * header (never in the address), and fails only as an [AbsException].
 *
 * A short-lived token is renewed when the server turns it down, or when it is about to run
 * out ([fresh]), and the call is made once more; the renewed sign-in goes to [onRenewed] to be
 * sealed away again, since the server takes each refresh token only once. One renewal runs at
 * a time, and calls that were turned down with the old token while it ran simply use the new one.
 */
internal class AbsClient(
    private val http: OkHttpClient,
    val base: HttpUrl,
    auth: AbsAuth?,
    private val onRenewed: (AbsAuth) -> Unit,
    /** Where the answers to reads are kept, to stand in while the server cannot be reached; none when null. */
    val kept: SavedAnswers? = null,
    private val clock: () -> Long,
) {
    @Volatile
    var auth: AbsAuth? = auth
        private set

    private val renewing = Mutex()

    /**
     * How far the server's clock runs ahead of the phone's, as its last answer's date said; null
     * before any answer gave one. Times the server notes are on its clock, the phone's on its own.
     */
    @Volatile
    var serverAheadMs: Long? = null
        private set

    /** The address of [path] under the server's address, with [params]. Carries no sign-in. */
    fun url(path: String, params: List<Pair<String, String>> = emptyList()): HttpUrl =
        base.newBuilder().addPathSegments(path).apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    /** The header the player sends with what it loads, with a token renewed first if it was about to run out. */
    suspend fun authorization(): String? {
        val current = auth ?: return null
        if (current.refresh != null && AbsTokens.expiresSoon(current.access, clock())) {
            try {
                renew(current)
            } catch (e: AbsException) {
                // The player's own request will be turned down and say so; nothing more to do here.
            }
        }
        return auth?.let { "Bearer ${it.access}" }
    }

    /**
     * A read. Its answer is kept, when [kept] is given, to stand in while the server cannot be
     * reached, unless it is where the owner is in an item ([PROGRESS]): that must be the server's own word.
     */
    suspend fun <T> get(path: String, params: List<Pair<String, String>>, reader: KSerializer<T>): T {
        val key = if (path.startsWith(PROGRESS)) null else "$path?" + params.joinToString("&") { "${it.first}=${it.second}" }
        return try {
            kept.through(key, { call(TextReader) { Request.Builder().url(url(path, params)) } }) { text -> json.decodeFromString(reader, text) }
        } catch (e: ServerException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AbsException(classify(e), cause = e)
        }
    }

    suspend fun <T> post(path: String, body: JsonElement?, reader: KSerializer<T>?, headers: Map<String, String> = emptyMap()): T {
        failFast()
        return call(reader) {
            Request.Builder().url(url(path)).post((body?.toString() ?: "{}").toRequestBody(JSON)).apply { headers.forEach(::header) }
        }
    }

    suspend fun patch(path: String, body: JsonElement) {
        failFast()
        call<Unit>(null) { Request.Builder().url(url(path)).patch(body.toString().toRequestBody(JSON)) }
    }

    private suspend fun <T> call(reader: KSerializer<T>?, build: () -> Request.Builder): T {
        val used = auth
        try {
            return once(build(), used, reader)
        } catch (e: AbsException) {
            if (e.status != 401 || used?.refresh == null) throw e
        }
        renew(used)
        return once(build(), auth, reader)
    }

    private suspend fun <T> once(builder: Request.Builder, with: AbsAuth?, reader: KSerializer<T>?): T {
        if (with != null) builder.header("Authorization", "Bearer ${with.access}")
        return send(builder.header("Accept", "application/json").build(), reader)
    }

    // Swaps the refresh token for a new pair, unless a renewal since [used] already did.
    private suspend fun renew(used: AbsAuth) = renewing.withLock {
        val current = auth ?: throw AbsException(SourceTrouble.SignedOut)
        if (current.access != used.access) return@withLock
        val refresh = current.refresh ?: throw AbsException(SourceTrouble.SignedOut)
        val request = Request.Builder().url(url("auth/refresh")).post("".toRequestBody(JSON))
            .header("x-refresh-token", refresh).header("Accept", "application/json").build()
        val reply = try {
            send(request, LoginReply.serializer())
        } catch (e: AbsException) {
            // A refresh token turned down has run out or was revoked: only signing in again helps.
            throw if (e.status == 401 || e.status == 403) AbsException(SourceTrouble.SignedOut, status = e.status) else e
        }
        val access = reply.user?.accessToken?.takeIf { it.isNotBlank() } ?: throw AbsException(SourceTrouble.Failed)
        val renewed = current.copy(access = access, refresh = reply.user.refreshToken?.takeIf { it.isNotBlank() } ?: refresh)
        auth = renewed
        onRenewed(renewed)
    }

    private suspend fun <T> send(request: Request, reader: KSerializer<T>?): T = try {
        http.fetch(request) { reply ->
            reply.headers.getDate("Date")?.let { serverAheadMs = it.time - clock() }
            when (reply.code) {
                401 -> throw AbsException(SourceTrouble.WrongSignIn, status = reply.code)
                // Turned away from one item (a library the account may not read, say) is about
                // that item; anywhere else it is the sign-in that is not good enough.
                403 -> throw if (aboutOneItem(request)) {
                    AbsException(SourceTrouble.Failed, aboutServer = false, status = 403)
                } else {
                    AbsException(SourceTrouble.WrongSignIn, status = 403)
                }
                // About the one thing asked for, not the server.
                400, 404 -> throw AbsException(SourceTrouble.Failed, aboutServer = false, status = reply.code)
            }
            if (!reply.isSuccessful) throw AbsException(SourceTrouble.Failed, status = reply.code)
            @Suppress("UNCHECKED_CAST")
            if (reader == null) return@fetch Unit as T
            val text = reply.body?.string() ?: throw AbsException(SourceTrouble.Failed)
            // A read that is kept wants the text itself, to keep it once it reads well.
            if (reader === TextReader) text as T else json.decodeFromString(reader, text)
        }
    } catch (e: AbsException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AbsException(classify(e), cause = e)
    }

    // Calls about one book, episode, cover or listening session, under whatever path the server lives at.
    private fun aboutOneItem(request: Request): Boolean {
        val path = request.url.encodedPath.removePrefix(base.encodedPath.trimEnd('/'))
        return ITEM_PATHS.any(path::startsWith)
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        private val ITEM_PATHS = listOf("/api/items/", "/api/session/", "/api/me/progress/")

        /** Where the owner is in an item: never answered from what is kept. */
        const val PROGRESS = "api/me/progress"

        // Marks a read that wants the answer's text as it came: an object of its own, so no other
        // reader of strings is taken for it.
        private object TextReader : KSerializer<String> by String.serializer()

        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }
    }
}
