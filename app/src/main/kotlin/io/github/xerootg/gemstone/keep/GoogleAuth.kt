/*
 * The token exchange and the access-token request follow gpsoauth
 * (https://github.com/simon-weber/gpsoauth), Copyright (c) 2015 Simon Weber, under the MIT
 * licence. See third_party/gpsoauth/LICENSE.
 */
package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.classify
import java.io.IOException

/**
 * Google's sign-in service as an Android phone's own Google account uses it. Two calls: one
 * trades the short-lived token Google's own sign-in page leaves behind for a lasting master
 * token, the other trades the master token for an access token to one app's scopes. Neither
 * ever carries a password. The service turns away a connection that offers ALPN, so [http]
 * offers none. [address] is the service's address, another one only in tests.
 */
class GoogleAuth(private val http: NoAlpnHttps, private val address: String = ADDRESS) {
    /** A master token and the account it belongs to. Prints as nothing but its type. */
    class Master(val email: String, val token: String) {
        override fun toString() = "Master"
    }

    /** An access token and when it runs out, in epoch seconds. Prints as nothing but its type. */
    class Access(val token: String, val expires: Long) {
        override fun toString() = "Access"
    }

    /** Why a call gave no token; for [Kind.Unreachable], [trouble] says whether the phone or the service was at fault. */
    class Failure(val kind: Kind, val trouble: SourceTrouble = SourceTrouble.Failed) : Exception(kind.name) {
        enum class Kind {
            /** No answer: the phone is offline or the service cannot be reached. */
            Unreachable,

            /** The service's certificate is not one the phone trusts: nothing was sent, and trying again will not help. */
            Untrusted,

            /** The token was turned down: Google signed this phone out, or the sign-in was not finished. */
            Refused,

            /** Google wants the sign-in made again on its own pages. */
            NeedsSignIn,

            /** An answer this code does not understand: the service works differently now. */
            Changed,
        }
    }

    /** Trades the sign-in page's [oauthToken] for a master token, on the phone [androidId]. */
    suspend fun exchange(oauthToken: String, androidId: String): Master {
        val answer = post(
            common("", androidId) + listOf(
                "service" to "ac2dm",
                "add_account" to "1",
                "ACCESS_TOKEN" to "1",
                "Token" to oauthToken,
                "callerSig" to CLIENT_SIG,
                "droidguard_results" to "dummy123",
            ),
        )
        val token = answer["Token"]?.takeIf { it.isNotEmpty() } ?: throw failureOf(answer)
        val email = answer["Email"]?.takeIf { it.isNotEmpty() } ?: throw Failure(Failure.Kind.Changed)
        return Master(email, token)
    }

    /** An access token to [scopes] for the app [app], made with [master] on the phone [androidId]. */
    suspend fun access(master: Master, androidId: String, scopes: String, app: String, now: () -> Long): Access {
        val answer = post(
            common(master.email, androidId) + listOf(
                "EncryptedPasswd" to master.token,
                "service" to scopes,
                "app" to app,
            ),
        )
        val token = answer["Auth"]?.takeIf { it.isNotEmpty() } ?: throw failureOf(answer)
        // The service says when it runs out; without that, it is taken to last a little under an hour.
        val expires = answer["Expiry"]?.toLongOrNull() ?: (now() + DEFAULT_LIFE)
        return Access(token, expires)
    }

    // The fields every call carries, as the phone's own account manager sends them.
    private fun common(email: String, androidId: String) = listOf(
        "accountType" to "HOSTED_OR_GOOGLE",
        "Email" to email,
        "has_permission" to "1",
        "source" to "android",
        "androidId" to androidId,
        "device_country" to "us",
        "operatorCountry" to "us",
        "lang" to "en",
        "sdk_version" to "17",
        "google_play_services_version" to "240913000",
        "client_sig" to CLIENT_SIG,
    )

    private suspend fun post(fields: List<Pair<String, String>>): Map<String, String> {
        // The answer is read whatever its status: a refusal comes with a 403 and says why in its body.
        val answer = try {
            http.post(address, fields, listOf("Accept-Encoding" to "identity", "User-Agent" to USER_AGENT))
        } catch (e: IOException) {
            val trouble = classify(e)
            throw Failure(if (trouble == SourceTrouble.Untrusted) Failure.Kind.Untrusted else Failure.Kind.Unreachable, trouble)
        }
        return parse(answer.body)
    }

    companion object {
        const val ADDRESS = "https://android.clients.google.com/auth"
        private const val USER_AGENT = "GoogleAuth/1.4"

        /** The signature of Google's own apps, which the service expects with every request. */
        const val CLIENT_SIG = "38918a453d07199354f8b19af05ec6562ced5788"
        private const val DEFAULT_LIFE = 50 * 60L

        /** The service's answer: one "name=value" a line. */
        fun parse(text: String): Map<String, String> =
            text.lineSequence().filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=', "") }

        // An answer with no token says why in its Error line. Only a plain refusal means the
        // token is dead; anything unfamiliar keeps it, as the next try may well work.
        private fun failureOf(answer: Map<String, String>) = Failure(
            when (answer["Error"]) {
                "BadAuthentication" -> Failure.Kind.Refused
                "NeedsBrowser", "DeviceManagementRequiredOrSyncDisabled" -> Failure.Kind.NeedsSignIn
                else -> Failure.Kind.Changed
            },
        )
    }
}
