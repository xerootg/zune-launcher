package io.github.xerootg.gemstone.todo.vikunja

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.troubleWords
import io.github.xerootg.gemstone.sources.ServerAddress
import io.github.xerootg.gemstone.sources.feeds.Blobs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/**
 * The owner's Vikunja: signing in and out, and the to-do read with the account. Signing out ends
 * the session at the server as its web pages do, then forgets the account, every task kept and
 * every change still waiting to be sent (the to-do lets its outbox go once no one is signed in).
 * Storage and the key store are only touched off the main thread.
 */
class Vikunja(val account: VikunjaAccount, private val api: VikunjaApi, cache: Blobs, outboxes: Outboxes<Held>, clock: () -> Long) {
    private val tokens = VikunjaTokens(account, api, clock)
    val todo = VikunjaTodo(account, api, tokens, cache, outboxes, clock)

    /** How the server signs in, as its public facts say: the providers it offers, and whether a user name and password will do ([local], for a local or an LDAP account). */
    sealed interface LookUp {
        data class Found(val server: HttpUrl, val frontend: HttpUrl, val providers: List<OidcProvider>, val local: Boolean) : LookUp
        data class Problem(val line: String) : LookUp
    }

    /** Asks the server at [typed] how one signs in there. */
    suspend fun lookUp(typed: String): LookUp {
        val server = VikunjaSignIn.server(typed) ?: return LookUp.Problem(ServerAddress.BAD_ADDRESS)
        return try {
            val info = api.info(server)
            val providers = if (info.auth.openId.enabled) info.auth.openId.providers.filter { it.key.isNotBlank() && it.authUrl.isNotBlank() } else emptyList()
            val password = info.auth.local.enabled || info.auth.ldap.enabled
            if (providers.isEmpty() && !password) return LookUp.Problem("this server offers no way to sign in that the launcher can use")
            LookUp.Found(server, VikunjaSignIn.frontend(info, server), providers, password)
        } catch (e: VikunjaException) {
            LookUp.Problem(
                when (e.kind) {
                    VikunjaException.Kind.Offline -> if (ServerAddress.guessedHttps(typed)) ServerAddress.NO_HTTPS else "cannot reach the server: check the address and that the phone is online"
                    VikunjaException.Kind.Untrusted -> troubleWords(SourceTrouble.Untrusted, "the server")
                    else -> "that address does not answer as a vikunja server"
                },
            )
        }
    }

    /** Trades the code [provider]'s page sent back to [redirect] for a session, and keeps it; null once signed in, or the line why not. */
    suspend fun signInWithCode(found: LookUp.Found, provider: OidcProvider, code: String, redirect: String): String? =
        keep(found, provider.name.ifBlank { provider.key }, OIDC_TWO_FACTOR) { api.openIdCallback(found.server, provider.key, code, redirect) }

    /** Signs in with a user name and password; neither is kept. Null once signed in, or the line why not. */
    suspend fun signInWithPassword(found: LookUp.Found, user: String, password: String, totp: String): String? =
        keep(found, "user name and password", PASSWORD_TWO_FACTOR) { api.login(found.server, user.trim(), password, totp) }

    /**
     * Forgets the account and every task kept, then ends the session at the server (whether or
     * not it answers). The account is forgotten once any renewal on its way has finished, so the
     * session ended is the one that renewal left. A JWT due for renewal has likely run out, and
     * the server would refuse to end the session with it, so it is renewed first with what was
     * kept, and with the kept JWT if that renewal fails; nothing renewed is kept. Seen through to
     * its end even if the page that asked goes, so no task is left kept for an account that is
     * gone.
     */
    suspend fun signOut() = withContext(Dispatchers.IO + NonCancellable) {
        // The to-do's session ends before the account goes, so nothing of it is sent or kept after.
        val (server, session) = todo.replace {
            tokens.settled {
                val held = account.addresses()?.first?.let { ServerAddress.of(it) } to account.session()
                account.forget()
                held
            }
        }
        if (server != null && session != null) {
            try {
                // A renewal that fails still leaves the kept JWT, which may yet be taken.
                val jwt = if (tokens.due(session.jwt)) {
                    try {
                        VikunjaTokens.issue(api, server, session).jwt
                    } catch (e: VikunjaException) {
                        session.jwt
                    }
                } else {
                    session.jwt
                }
                api.logout(server, jwt)
            } catch (e: VikunjaException) {
                // Signed out here all the same; the server ends an unused session on its own.
            }
        }
    }

    private suspend fun keep(found: LookUp.Found, via: String, twoFactor: String, issue: suspend () -> Issued): String? = withContext(Dispatchers.IO) { save(found, via, twoFactor, issue) }

    private suspend fun save(found: LookUp.Found, via: String, twoFactor: String, issue: suspend () -> Issued): String? = try {
        val issued = issue()
        val user = api.user(found.server, issued.jwt)
        // Saved only once the to-do's old session has ended, and used only by the new one, so
        // nothing begun under the account before is sent with this one.
        todo.replace {
            account.save(found.server.toString(), found.frontend.toString(), user.name.ifBlank { user.username }, via, VikunjaSession(issued.jwt, issued.refresh), user.id)
        }
        null
    } catch (e: VikunjaException) {
        when (e.kind) {
            VikunjaException.Kind.Offline -> "cannot reach the server: check that the phone is online, then try again"
            VikunjaException.Kind.Untrusted -> troubleWords(SourceTrouble.Untrusted, "vikunja")
            VikunjaException.Kind.SignedOut -> "vikunja turned the sign-in down"
            // The server's own two-factor code is missing or wrong.
            else -> if (e.status == 412) twoFactor else if (e.status in 400..499) "vikunja turned the sign-in down" else "vikunja answered with an error"
        }
    }

    private companion object {
        const val OIDC_TWO_FACTOR = "your vikunja account asks for its own two-factor code, which this way of signing in cannot send yet: sign in with a user name and password instead, where your server takes them"
        const val PASSWORD_TWO_FACTOR = "the two-factor code is missing or wrong: type the current one and try again"
    }
}
