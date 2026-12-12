package io.github.xerootg.gemstone.sources.audiobookshelf

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerAddress
import io.github.xerootg.gemstone.sources.troubleLine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/** How a sign-in ended: with what to keep for the account, or with one line saying why not. */
internal sealed interface AbsSignInResult {
    /** Signed in; [user] is who the server says the sign-in belongs to, when it says. */
    class Done(val address: HttpUrl, val auth: AbsAuth, val label: String, val user: String? = null) : AbsSignInResult
    class Refused(val line: String) : AbsSignInResult
}

/**
 * Signing in to an Audiobookshelf server. Its status page is read first, which proves the
 * address is an Audiobookshelf server before any password is sent to it. Then either the user
 * name and password are exchanged for tokens, of which only the tokens are kept, or an API key
 * made on the server is tried once and kept as it is.
 */
internal object AbsSignIn {
    const val NOT_ABS = "the server answered, but not as an audiobookshelf server"
    const val NOT_SET_UP = "the server is not set up yet: finish its setup in a browser first"
    const val TOO_MANY = "the server is refusing sign-ins for a while after too many tries: wait, then try again"
    const val APP = "audiobookshelf"

    suspend fun signIn(
        http: OkHttpClient,
        address: String,
        user: String,
        secret: String,
        useKey: Boolean,
        deviceId: String,
        clock: () -> Long = System::currentTimeMillis,
    ): AbsSignInResult {
        val base = addressOf(address) ?: return AbsSignInResult.Refused(ServerAddress.BAD_ADDRESS)
        val open = AbsClient(http, base, null, {}, clock = clock)
        return try {
            val status = open.get("status", emptyList(), StatusInfo.serializer())
            if (!isAbs(status)) return AbsSignInResult.Refused(NOT_ABS)
            if (status.isInit == false) return AbsSignInResult.Refused(NOT_SET_UP)
            var who: String? = null
            val auth = if (useKey) {
                val keyed = AbsAuth(secret, null, deviceId)
                // Any call that needs a sign-in proves the key; this one also says who it is.
                who = AbsClient(http, base, keyed, {}, clock = clock).post("api/authorize", null, LoginReply.serializer()).user?.username?.takeIf { it.isNotBlank() }
                keyed
            } else {
                val body = buildJsonObject {
                    put("username", user)
                    put("password", secret)
                }
                // Asked for, the server hands back a refresh token as well, rather than set it as a cookie.
                val reply = open.post("login", body, LoginReply.serializer(), mapOf("x-return-tokens" to "true"))
                who = reply.user?.username?.takeIf { it.isNotBlank() }
                tokensOf(reply, deviceId) ?: return AbsSignInResult.Refused(NOT_ABS)
            }
            AbsSignInResult.Done(base, auth, base.host, who)
        } catch (e: AbsException) {
            // An address typed without a scheme was tried as https; a home server often has none.
            val guessed = ServerAddress.guessedHttps(address)
            val line = when {
                guessed && e.trouble == SourceTrouble.Unreachable -> ServerAddress.NO_HTTPS
                e.status == TOO_MANY_STATUS -> TOO_MANY
                // A missing status page means this is not an Audiobookshelf server at all.
                !e.aboutServer -> NOT_ABS
                else -> troubleLine(e.trouble)
            }
            AbsSignInResult.Refused(line)
        }
    }

    /** Whether a status answer is Audiobookshelf's: newer servers say so, older ones only report whether they are set up. */
    fun isAbs(status: StatusInfo): Boolean = status.app?.equals(APP, ignoreCase = true) ?: (status.isInit != null)

    /**
     * What to keep from a sign-in: the short-lived token and its refresh token where the server
     * gives them, otherwise the old token that never expires. Null when there is neither.
     */
    fun tokensOf(reply: LoginReply, deviceId: String): AbsAuth? {
        val user = reply.user ?: return null
        val access = user.accessToken?.takeIf { it.isNotBlank() }
        val refresh = user.refreshToken?.takeIf { it.isNotBlank() }
        if (access != null && refresh != null) return AbsAuth(access, refresh, deviceId)
        val old = user.token?.takeIf { it.isNotBlank() } ?: access ?: return null
        return AbsAuth(old, null, deviceId)
    }

    /**
     * The server's address as typed, made whole (see [ServerAddress.of]), without the path of a
     * page of its web app or its API, which an owner may have copied from the browser. A path
     * before those stays: a server can live under one, such as "/audiobookshelf".
     */
    fun addressOf(typed: String): HttpUrl? = ServerAddress.of(typed) { segments ->
        val page = segments.indexOfFirst { it.lowercase() in WEB_PAGES }
        if (page >= 0) segments.take(page) else segments
    }

    private const val TOO_MANY_STATUS = 429
    private val WEB_PAGES = setOf("login", "library", "item", "config", "api", "audiobook", "podcast", "author", "collection")
}
