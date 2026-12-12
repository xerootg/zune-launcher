package io.github.xerootg.gemstone.keep

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.troubleWords
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The owner's sign-in to Google Keep: the master token Google's sign-in page was traded for, and
 * the short-lived access tokens made from it for the notes app's scopes.
 *
 * The master token reaches most of the owner's Google account, so it is kept only sealed (in
 * [values], under a key [box] holds in the phone's key store), opened into memory when first
 * needed, and sent only to Google's sign-in service. Access tokens are sealed the same way, each
 * tied to the account it was made for. Neither is ever logged or shown. Signing out, or Google
 * no longer taking the master token, deletes both, tells every [onSignOut] listener (the lists
 * drop what they keep) and wipes the sign-in's browser view ([clearBrowser]).
 */
class KeepAccount(
    private val values: KeyValues,
    private val box: SecretBox,
    private val auth: GoogleAuth,
    private val clearBrowser: () -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val newDeviceId: () -> String = ::randomDeviceId,
) {
    /** Where the sign-in stands, for the settings page and the lists. */
    sealed interface State {
        /** The sealed sign-in is still being opened. */
        data object Opening : State

        /** Not signed in; [line] says why when it was not the owner's own doing. */
        data class SignedOut(val line: String? = null) : State
        data class SignedIn(val email: String) : State
    }

    /**
     * Why no access token could be had. [unreached] is set when Google could not be reached at
     * all (the phone offline, or Google not answering), so nothing that waited on the token was sent.
     */
    class Trouble(val line: String, val signedOut: Boolean = false, val unreached: SourceTrouble? = null) : Exception(line)

    @Serializable
    private class Stored(val email: String, val token: String, val deviceId: String)

    @Serializable
    private class StoredAccess(val email: String, val token: String, val expires: Long)

    private val opening = Mutex()
    private val renewing = Mutex()

    // Written only under [this]; read anywhere.
    @Volatile private var stored: Stored? = null
    @Volatile private var opened = false
    @Volatile private var access: StoredAccess? = null

    private val _state = MutableStateFlow<State>(State.Opening)
    val state: StateFlow<State> = _state

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Calls [forget] whenever the sign-in goes, until the returned call stops it. */
    fun onSignOut(forget: () -> Unit): () -> Unit {
        listeners += forget
        return { listeners -= forget }
    }

    /** Opens the sealed sign-in, once; its state follows. Runs its storage and key store work off the main thread. */
    suspend fun open() {
        if (opened) return
        withContext(Dispatchers.IO) {
            opening.withLock {
                if (opened) return@withLock
                val sealed = values.get(KEY)
                val found = sealed?.let(box::open)?.let { decode(Stored.serializer(), it) }
                when {
                    // One the key store can no longer open (it was reset) is of no use: it goes,
                    // and the owner is told to sign in again.
                    sealed != null && found == null -> forget(UNREADABLE)
                    // No sign-in, as after importing settings that had none: an access token and
                    // notes left from an earlier one go too.
                    found == null -> forget(null, wipeBrowser = false)
                    else -> synchronized(this@KeepAccount) {
                        stored = found
                        opened = true
                        _state.value = State.SignedIn(found.email)
                    }
                }
            }
        }
    }

    /**
     * Finishes signing in with the token Google's sign-in page left in [oauthToken]: trades it
     * for a master token, proves that by asking for an access token, and only then seals it.
     * Null when it worked, otherwise the one line why not. The token is not kept anywhere; the
     * caller clears the browser view's copy whatever happens.
     */
    suspend fun signIn(oauthToken: String): String? = withContext(Dispatchers.IO) {
        val deviceId = newDeviceId()
        val (master, first) = try {
            val master = auth.exchange(oauthToken, deviceId)
            master to auth.access(master, deviceId, KeepApi.SCOPES, KeepApi.APP, clock)
        } catch (e: GoogleAuth.Failure) {
            return@withContext when (e.kind) {
                GoogleAuth.Failure.Kind.Unreachable -> if (e.trouble == SourceTrouble.Offline) SIGN_IN_OFFLINE else UNREACHABLE
                GoogleAuth.Failure.Kind.Untrusted -> troubleWords(SourceTrouble.Untrusted, SERVICE)
                GoogleAuth.Failure.Kind.Refused, GoogleAuth.Failure.Kind.NeedsSignIn -> DID_NOT_TAKE
                GoogleAuth.Failure.Kind.Changed -> NEEDS_UPDATE
            }
        }
        // Backing out while Google was asked keeps nothing; from here on it finishes, so a
        // sign-in is never half kept.
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val signed = Stored(master.email, master.token, deviceId)
            try {
                values.put(KEY, box.seal(json.encodeToString(Stored.serializer(), signed)))
            } catch (e: Exception) {
                // The key store can refuse (locked, reset, or broken on some phones).
                return@withContext CANNOT_SAVE
            }
            synchronized(this@KeepAccount) {
                // A sign-in to another account starts from nothing.
                if (stored?.email != signed.email) listeners.forEach { it() }
                stored = signed
                opened = true
                keepAccess(StoredAccess(signed.email, first.token, first.expires))
                _state.value = State.SignedIn(signed.email)
            }
            null
        }
    }

    /** Signs out: deletes the tokens from the phone, drops what the lists keep and wipes the browser view. Off the main thread. */
    suspend fun signOut() = withContext(Dispatchers.IO) { forget(null) }

    /**
     * An access token for the notes sync. A kept one still good for a few minutes is used unless
     * [renew] (the service turned it down); otherwise a new one is asked for. Throws [Trouble]
     * with the line to show; Google no longer taking the master token signs out.
     */
    suspend fun accessToken(renew: Boolean = false): String {
        open()
        val account = stored ?: throw Trouble(SIGNED_OUT, signedOut = true)
        if (!renew) current(account)?.let { return it }
        return renewing.withLock {
            if (!renew) current(account)?.let { return@withLock it }
            val made = try {
                auth.access(GoogleAuth.Master(account.email, account.token), account.deviceId, KeepApi.SCOPES, KeepApi.APP, clock)
            } catch (e: GoogleAuth.Failure) {
                throw when (e.kind) {
                    GoogleAuth.Failure.Kind.Unreachable -> Trouble(troubleWords(e.trouble, SERVICE), unreached = e.trouble)
                    // Not a matter of reach: nothing waits for it, and the line names the certificate.
                    GoogleAuth.Failure.Kind.Untrusted -> Trouble(troubleWords(SourceTrouble.Untrusted, SERVICE))
                    GoogleAuth.Failure.Kind.Changed -> Trouble(NEEDS_UPDATE)
                    GoogleAuth.Failure.Kind.Refused -> Trouble(DROPPED, signedOut = true).also { dropIf(account, DROPPED) }
                    GoogleAuth.Failure.Kind.NeedsSignIn -> Trouble(SIGN_IN_AGAIN, signedOut = true).also { dropIf(account, SIGN_IN_AGAIN) }
                }
            }
            synchronized(this) {
                // Signed out while Google was asked: the token made for the account gone is never used.
                if (stored !== account) throw Trouble(SIGNED_OUT, signedOut = true)
                keepAccess(StoredAccess(account.email, made.token, made.expires))
            }
            made.token
        }
    }

    /** The signed-in account's address, or null; for tying kept notes to the account they came from. */
    fun email(): String? = stored?.email

    // A kept access token for [account] still good for a few minutes, from memory or the phone.
    private fun current(account: Stored): String? {
        val kept = access ?: values.get(ACCESS)?.let(box::open)?.let { decode(StoredAccess.serializer(), it) }?.also { access = it }
        return kept?.takeIf { it.email == account.email && it.expires - MARGIN > clock() }?.token
    }

    // Called under [this]. A token that cannot be sealed is still used for this run.
    private fun keepAccess(made: StoredAccess) {
        access = made
        try {
            values.put(ACCESS, box.seal(json.encodeToString(StoredAccess.serializer(), made)))
        } catch (e: Exception) {
            values.put(ACCESS, null)
        }
    }

    // Once only: a second call turned down with the same sign-in finds it already gone.
    private fun dropIf(account: Stored, line: String) {
        synchronized(this) { if (stored !== account) return }
        forget(line)
    }

    private fun forget(line: String?, wipeBrowser: Boolean = true) {
        synchronized(this) {
            values.put(KEY, null)
            values.put(ACCESS, null)
            stored = null
            access = null
            opened = true
            _state.value = State.SignedOut(line)
        }
        listeners.forEach { it() }
        if (wipeBrowser) clearBrowser()
    }

    companion object {
        /** The sealed sign-in: the account's address, the master token and this phone's id with Google. */
        const val KEY = "keep:account"

        /** The sealed access token, made again from the master token whenever it runs out. */
        const val ACCESS = "keep:access"

        // Seconds before an access token runs out that a new one is asked for, so a tick never
        // goes out with one about to be turned down.
        private const val MARGIN = 5 * 60L

        const val SIGNED_OUT = "not signed in to google keep"
        const val DROPPED = "signed out by google: sign in again"
        const val SIGN_IN_AGAIN = "google wants you to sign in again"
        const val UNREADABLE = "this phone could not open the saved sign-in: sign in again"
        /** The service as every line names it. */
        const val SERVICE = "google keep"
        const val SIGN_IN_OFFLINE = "offline: the phone does not reach the internet now; sign in again once it does"
        const val NEEDS_UPDATE = "this provider needs an update"
        const val UNREACHABLE = "cannot reach google: check that the phone is online, then sign in again"
        const val DID_NOT_TAKE = "the sign-in did not finish: sign in again"
        const val CANNOT_SAVE = "the sign-in worked, but this phone could not store it safely: try again"

        private val json = Json { ignoreUnknownKeys = true }

        private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, text: String): T? = try {
            json.decodeFromString(serializer, text)
        } catch (e: Exception) {
            null
        }

        // The id this phone gives itself with Google: sixteen hex digits, new at each sign-in.
        private fun randomDeviceId(): String = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
