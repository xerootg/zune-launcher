package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * Scrobbling's parts that outlive any one screen or the playback service: the settings, the
 * queue of listens waiting, and how to reach the service. The playback service does the
 * reporting with these (see [Scrobbler]); the settings pages read and change them.
 */
class Scrobbling(val settings: ScrobbleSettings, val queue: ListenQueue, private val http: OkHttpClient, private val client: ClientInfo) {
    fun clientFor(base: HttpUrl) = ListenBrainzClient(http, base, client)

    /**
     * The one sender for the whole app: a playback service started again while the last one's
     * batch is still on its way waits for that batch to settle instead of sending from the
     * same queue alongside it.
     */
    val sender = ListenSender(settings, queue, ::clientFor)

    /**
     * Checks [token] with the server at [typed] (the public service when empty) and, when it is
     * good, saves it with the user it belongs to. Null when it worked, otherwise the one line
     * that says why not. The token is not kept anywhere else.
     */
    suspend fun signIn(typed: String, token: String): String? {
        val base = addressOf(typed) ?: return ServerAddress.BAD_ADDRESS
        val clean = token.trim()
        // A token is plain letters, digits and signs; anything else (a pasted invisible
        // character, a curly quote) could not even be put in a request.
        if (clean.any { it !in '!'..'~' }) return NOT_A_TOKEN
        return when (val check = clientFor(base).validate(clean)) {
            is TokenCheck.Valid -> withContext(Dispatchers.IO) {
                try {
                    settings.save(base.toString(), check.user, clean)
                    null
                } catch (e: Exception) {
                    // The key store can refuse (locked, reset, or broken on some phones).
                    CANNOT_SAVE
                }
            }
            TokenCheck.Invalid -> REFUSED
            is TokenCheck.Trouble -> troubleLine(check.trouble, ServerAddress.guessedHttps(typed) && typed.isNotBlank())
        }
    }

    /**
     * Forgets the token, and the listens waiting for it, which now have nowhere to go. Finished
     * even if the page that asked is left at once: the owner was told it is gone.
     */
    suspend fun forget() = withContext(NonCancellable + Dispatchers.IO) {
        settings.forget()
        queue.clear()
    }

    companion object {
        const val REFUSED = "the server turned the token down: copy it again from your listenbrainz profile"
        const val NOT_A_TOKEN = "that does not look like a listenbrainz token: copy it again from your listenbrainz profile"
        const val CANNOT_SAVE = "the token is good, but this phone could not store it safely: try again"

        /**
         * The API's root for what was typed: the public service when nothing was, and without
         * the call names an owner may have copied along with it.
         */
        fun addressOf(typed: String): HttpUrl? {
            if (typed.isBlank()) return ServerAddress.of(ScrobbleSettings.DEFAULT_ADDRESS)
            return ServerAddress.of(typed) { segments ->
                var left = segments
                if (left.lastOrNull() in CALLS) left = left.dropLast(1)
                if (left.lastOrNull() == "1") left = left.dropLast(1)
                left
            }
        }

        private val CALLS = setOf("validate-token", "submit-listens")

        private fun troubleLine(trouble: SourceTrouble, guessed: Boolean): String = when (trouble) {
            SourceTrouble.Offline -> "offline: try again once the phone has a network"
            SourceTrouble.Unreachable -> if (guessed) ServerAddress.NO_HTTPS else "cannot reach the server: check the address and that the phone is online"
            SourceTrouble.Untrusted -> "the server's certificate is not trusted by this phone"
            else -> "the server answered with an error, or does not speak the listenbrainz api"
        }
    }
}
