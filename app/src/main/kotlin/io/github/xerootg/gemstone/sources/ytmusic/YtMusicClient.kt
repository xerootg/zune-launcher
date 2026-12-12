package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import io.github.xerootg.gemstone.sources.fetch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Why a call to the interface went wrong. [Kind.Changed] is an answer that no longer looks like
 * what this client reads, or a request the interface no longer takes: the client needs an update,
 * and asking again will not help. [Kind.SignedOut] is a call that needs the owner's session made
 * without one, or with one the service no longer accepts. Messages name only the kind of trouble,
 * never what was asked, and never anything of a session.
 */
internal class YtMusicException(val kind: Kind, message: String) : Exception(message) {
    /**
     * [Offline]: not tried, the phone's network does not reach the internet now. [Untrusted]: the
     * service answered with a certificate this phone does not trust; asking again as it is will
     * not help, so nothing waits to be sent again for it.
     */
    enum class Kind { Offline, Unreachable, Untrusted, Refused, Changed, SignedOut }
}

/**
 * Where a client finds the owner's session, if any (see [YtMusicAccount]). [generation] goes up
 * whenever the session comes or goes, so nothing answered for one session is ever used for the
 * next, or once signed out.
 */
internal interface YtSessionHolder {
    val generation: Int

    suspend fun session(): YtSession?

    /** The service no longer accepts [session]: it is dropped, once, and calls go on anonymously. */
    fun rejected(session: YtSession)

    /** An answer made for the session of [generation], for the ratings it shows. */
    fun heard(answer: JsonObject, generation: Int)
}

// A signed call the service answered as if nobody were signed in, or refused for its session.
private class Rejected : Exception()

/**
 * Calls the interface. Anonymously by default: no account, no cookies, and no identifier but the
 * country the phone is set to, which picks the charts; answers are always asked for in English.
 *
 * A call asked [signed] carries the owner's session from [holder] when there is one, and only to
 * an address [signs] allows (the service's own host over https), on a client that follows no
 * redirect, so a session never goes anywhere else. A signed call the service turns down for its
 * session drops the session ([YtSessionHolder.rejected]) and is made once more anonymously, so
 * nothing loops; calls that only make sense signed (a rating) say [YtMusicException.Kind.SignedOut]
 * instead.
 *
 * The last few answers are kept in memory for a few minutes, those of signed calls apart and only
 * for the session that asked; two asks for the same thing at once share one call, so the rows of
 * one page asking for the same thing ask the service once. [forget] lets every kept answer go.
 * Nothing is written anywhere, and nothing about what was asked is logged.
 */
internal class YtMusicClient(
    private val http: OkHttpClient,
    private val base: HttpUrl = YtMusicInterface.BASE,
    private val locale: Locale = Locale.getDefault(),
    private val off: AtomicBoolean = AtomicBoolean(false),
    private val holder: YtSessionHolder? = null,
    private val signs: (HttpUrl) -> Boolean = YtMusicInterface::signable,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Kept(val at: Long, val answer: JsonObject, val signed: Boolean)

    // Least used dropped first. Guarded by itself.
    private val kept = object : LinkedHashMap<String, Kept>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept>) = size > KEPT
    }

    // An ask holds the lock its key falls on while it calls, so a second ask for the same thing
    // waits and then finds the answer kept. A few locks shared by all keys keep asks for different
    // things mostly apart without a lock per key to clean up.
    private val asking = Array(LOCKS) { Mutex() }

    // Signed calls never follow a redirect: one to another host would take the session with it.
    private val signedHttp: OkHttpClient by lazy { http.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    /** A page; [fresh] asks the service even when an answer is kept, for what must be up to date. */
    suspend fun browse(browseId: String, params: String? = null, signed: Boolean = false, fresh: Boolean = false): JsonObject =
        call(YtMusicInterface.BROWSE, signed = signed, fresh = fresh) {
        put("browseId", browseId)
        if (params != null) put("params", params)
    }

    /**
     * A page, made sense of by [read]. An answer [read] turns down is not kept, so asking again
     * asks the service again rather than finding the same answer.
     */
    suspend fun <T> browse(browseId: String, read: (JsonObject) -> T): T = reading(read, YtMusicInterface.BROWSE) { put("browseId", browseId) }

    /** A search, made sense of by [read], an answer it turns down not kept, as for [browse]. */
    suspend fun <T> search(query: String, params: String, read: (JsonObject) -> T): T = reading(read, YtMusicInterface.SEARCH) {
        put("query", query)
        put("params", params)
    }

    /** The next page of a search, made sense of by [read], as for [search]. */
    suspend fun <T> searchMore(token: String, read: (JsonObject) -> T): T = reading(read, YtMusicInterface.SEARCH, token) {}

    private suspend fun <T> reading(read: (JsonObject) -> T, endpoint: String, token: String? = null, fields: JsonObjectBuilder.() -> Unit): T {
        val (url, body) = request(endpoint, token, fields)
        val answer = call(url, body, signed = false)
        return try {
            read(answer)
        } catch (e: YtMusicException) {
            synchronized(kept) { kept.remove(keyOf(url, body, null)) }
            throw e
        }
    }

    /** The next page of a list the interface handed a [token] for, [signed] and [fresh] as the first page was. */
    suspend fun browseMore(token: String, signed: Boolean = false, fresh: Boolean = false): JsonObject = call(YtMusicInterface.BROWSE, token, signed, fresh) {}

    suspend fun search(query: String, params: String): JsonObject = call(YtMusicInterface.SEARCH) {
        put("query", query)
        put("params", params)
    }

    suspend fun searchMore(token: String): JsonObject = call(YtMusicInterface.SEARCH, token) {}

    /** What plays next after a song, which starts with the song itself. */
    suspend fun next(videoId: String, signed: Boolean = false): JsonObject = call(YtMusicInterface.NEXT, signed = signed) {
        put("videoId", videoId)
        put("isAudioOnly", true)
    }

    /**
     * A mix: what the interface queues in [playlistId], from the song [videoId] where one is
     * given, with the [params] the playlist was named with. Asked afresh every time and never
     * kept, so starting the same mix again gets a new one rather than a copy of the last.
     */
    suspend fun mix(videoId: String?, playlistId: String, params: String?, signed: Boolean): JsonObject =
        call(YtMusicInterface.NEXT, signed = signed, fresh = true) {
            if (videoId != null) put("videoId", videoId)
            put("playlistId", playlistId)
            if (params != null) put("params", params)
            put("isAudioOnly", true)
        }

    /** More of a mix, from the [token] its last answer handed out: sent in the body, as this call takes it. Never kept. */
    suspend fun mixMore(token: String, signed: Boolean): JsonObject = call(YtMusicInterface.NEXT, signed = signed, fresh = true) {
        put("continuation", token)
        put("isAudioOnly", true)
    }

    /**
     * The name of the account [session] belongs to, asked with that session alone, before it is
     * kept anywhere: what proves a sign-in worked. Never kept.
     */
    suspend fun accountName(session: YtSession): String {
        val (url, body) = request(YtMusicInterface.ACCOUNT_MENU, null) {}
        if (!signs(url)) throw YtMusicException(YtMusicException.Kind.SignedOut, "not a host a session goes to")
        val answer = try {
            send(url, body, session)
        } catch (e: Rejected) {
            throw YtMusicException(YtMusicException.Kind.SignedOut, "the sign-in did not take")
        }
        return YtMusicParser.accountName(answer)
    }

    /**
     * Sets the owner's rating of [videoId] on their account; never kept, never made anonymously.
     * Given [generation], it goes only with that session: one signed in since is never used.
     */
    suspend fun rate(videoId: String, rating: Rating, generation: Int? = null) {
        val endpoint = when (rating) {
            Rating.Liked -> YtMusicInterface.LIKE
            Rating.Disliked -> YtMusicInterface.DISLIKE
            Rating.Neutral -> YtMusicInterface.REMOVE_LIKE
        }
        val (url, body) = request(endpoint, null) { putJsonObject("target") { put("videoId", videoId) } }
        ask(url, body, signed = true, anonymously = false, onlyFor = generation)
    }

    /** Lets every kept answer go, signed or not: the session came or went. */
    fun forget() = synchronized(kept) { kept.clear() }

    /** Lets every kept answer of a signed call go: a rating changed, so they may show the old one. */
    fun forgetSigned() = synchronized(kept) { kept.values.removeAll { it.signed } }

    private suspend fun call(endpoint: String, token: String? = null, signed: Boolean = false, fresh: Boolean = false, fields: JsonObjectBuilder.() -> Unit): JsonObject {
        val (url, body) = request(endpoint, token, fields)
        // Fresh: neither read from nor kept, so it can never stand in for a later ask either.
        return if (fresh) ask(url, body, signed) else call(url, body, signed)
    }

    // Where an ask goes and what it says.
    private fun request(endpoint: String, token: String?, fields: JsonObjectBuilder.() -> Unit): Pair<HttpUrl, String> {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", YtMusicInterface.CLIENT_NAME)
                    put("clientVersion", YtMusicInterface.CLIENT_VERSION)
                    put("hl", YtMusicInterface.LANGUAGE)
                    if (locale.country.isNotEmpty()) put("gl", locale.country)
                }
            }
            fields()
        }.toString()
        val url = base.newBuilder().addPathSegments(endpoint)
            .addQueryParameter(YtMusicInterface.PARAM_KEY, YtMusicInterface.KEY)
            .addQueryParameter(YtMusicInterface.PARAM_PRETTY_PRINT, "false")
            .apply {
                if (token != null) {
                    for (name in YtMusicInterface.CONTINUATION_PARAMS) addQueryParameter(name, token)
                    addQueryParameter(YtMusicInterface.PARAM_TYPE, YtMusicInterface.CONTINUATION_TYPE)
                }
            }.build()
        return url to body
    }

    // A signed call's answers are kept under the session generation that asked, so another
    // session, or none, never finds them.
    private fun keyOf(url: HttpUrl, body: String, generation: Int?) = if (generation == null) "$url\n$body" else "$url\n$body\n#$generation"

    private suspend fun call(url: HttpUrl, body: String, signed: Boolean): JsonObject {
        val generation = if (signed) holder?.generation else null
        val key = keyOf(url, body, generation)
        return asking[Math.floorMod(key.hashCode(), LOCKS)].withLock {
            synchronized(kept) { kept[key]?.takeIf { clock() - it.at < KEEP_MS }?.answer } ?: ask(url, body, signed).also { answer ->
                // Not kept when the session changed while asking: it would outlive the session. Checked
                // under the same lock [forget] clears under, so a sign-out between the two cannot slip by.
                synchronized(kept) { if (!signed || generation == holder?.generation) kept[key] = Kept(clock(), answer, generation != null) }
            }
        }
    }

    private suspend fun ask(url: HttpUrl, body: String, signed: Boolean, anonymously: Boolean = true, onlyFor: Int? = null): JsonObject {
        val holder = holder?.takeIf { signed && signs(url) }
        val generation = holder?.generation
        val session = holder?.session()
        // Read after the session, so a generation still the same means the session is of it.
        if (onlyFor != null && holder?.generation != onlyFor) throw YtMusicException(YtMusicException.Kind.SignedOut, "another session")
        if (session == null) {
            if (!anonymously) throw YtMusicException(YtMusicException.Kind.SignedOut, "not signed in")
            return send(url, body, null)
        }
        return try {
            send(url, body, session).also { holder.heard(it, generation ?: 0) }
        } catch (e: Rejected) {
            holder.rejected(session)
            if (!anonymously) throw YtMusicException(YtMusicException.Kind.SignedOut, "the service signed the session out")
            send(url, body, null)
        }
    }

    // One call, signed with [session] when given; the only place a session meets a request.
    private suspend fun send(url: HttpUrl, body: String, session: YtSession?): JsonObject {
        // Switched off: the screens still holding the catalogue get nothing, as if unreachable.
        if (off.get()) throw YtMusicException(YtMusicException.Kind.Unreachable, "switched off")
        val request = Request.Builder().url(url)
            .header("User-Agent", YtMusicInterface.USER_AGENT)
            .header(YtMusicInterface.HEADER_CLIENT_NAME, YtMusicInterface.CLIENT_NAME)
            .header(YtMusicInterface.HEADER_CLIENT_VERSION, YtMusicInterface.CLIENT_VERSION)
            .header(YtMusicInterface.HEADER_ORIGIN, YtMusicInterface.ORIGIN)
            .header("Referer", YtMusicInterface.REFERER)
            .apply {
                if (session != null) {
                    header("Cookie", session.cookieHeader)
                    header(YtMusicInterface.HEADER_AUTHORIZATION, session.authorization(clock() / 1000))
                }
            }
            .post(body.toRequestBody(JSON))
            .build()
        val answer = try {
            (if (session != null) signedHttp else http).fetch(request) { reply ->
                when {
                    reply.isSuccessful -> reply.body?.string() ?: throw YtMusicException(YtMusicException.Kind.Changed, "an empty answer")
                    // The session itself turned down. A 403 is not taken as that: rate limits and
                    // checks for automated use answer with it too, and must not sign the owner out.
                    session != null && reply.code == 401 -> throw Rejected()
                    // The interface turns down a request it no longer understands with a 400.
                    reply.code == 400 -> throw YtMusicException(YtMusicException.Kind.Changed, "the request was not understood")
                    else -> throw YtMusicException(YtMusicException.Kind.Refused, "the service answered ${reply.code}")
                }
            }
        } catch (e: IOException) {
            // Named as every network failure is: only a failure to reach is "unreachable".
            val kind = when (classify(e)) {
                SourceTrouble.Offline -> YtMusicException.Kind.Offline
                SourceTrouble.Untrusted -> YtMusicException.Kind.Untrusted
                else -> YtMusicException.Kind.Unreachable
            }
            throw YtMusicException(kind, "no answer: ${e.javaClass.simpleName}")
        }
        val parsed = try {
            json.parseToJsonElement(answer).jsonObject
        } catch (e: SerializationException) {
            throw YtMusicException(YtMusicException.Kind.Changed, "the answer is not JSON")
        } catch (e: IllegalArgumentException) {
            throw YtMusicException(YtMusicException.Kind.Changed, "the answer is not an object")
        }
        if (session != null && YtMusicParser.loggedOut(parsed)) throw Rejected()
        return parsed
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }
        // A whole parsed page is large, so only the last few are kept.
        private const val KEPT = 12
        private const val LOCKS = 8

        /** How long an answer, and what was read on from it, is used again. */
        const val KEEP_MS = 10 * 60_000L
    }
}
