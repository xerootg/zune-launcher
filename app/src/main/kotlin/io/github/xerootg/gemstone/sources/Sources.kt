package io.github.xerootg.gemstone.sources

import android.util.Log
import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.media.CombinedSource
import io.github.xerootg.gemstone.media.LabelledSource
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.sources.audiobookshelf.AbsAuth
import io.github.xerootg.gemstone.sources.audiobookshelf.AbsClient
import io.github.xerootg.gemstone.sources.audiobookshelf.AbsDevice
import io.github.xerootg.gemstone.sources.audiobookshelf.AbsSignIn
import io.github.xerootg.gemstone.sources.audiobookshelf.AbsSignInResult
import io.github.xerootg.gemstone.sources.audiobookshelf.AudiobookshelfSource
import io.github.xerootg.gemstone.sources.audiobookshelf.WaitingPlace
import io.github.xerootg.gemstone.sources.feeds.FeedSource
import io.github.xerootg.gemstone.sources.gpodder.GpodderAuth
import io.github.xerootg.gemstone.sources.gpodder.GpodderClient
import io.github.xerootg.gemstone.sources.gpodder.GpodderSignIn
import io.github.xerootg.gemstone.sources.gpodder.GpodderSignInResult
import io.github.xerootg.gemstone.sources.gpodder.GpodderSource
import io.github.xerootg.gemstone.sources.immich.ImmichClient
import io.github.xerootg.gemstone.sources.immich.ImmichSignIn
import io.github.xerootg.gemstone.sources.immich.ImmichSignInResult
import io.github.xerootg.gemstone.sources.immich.ImmichSource
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinAuth
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClient
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClientInfo
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinSignIn
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinSignInResult
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinSource
import io.github.xerootg.gemstone.sources.jellyfin.PhoneCodecs
import io.github.xerootg.gemstone.sources.subsonic.SignIn
import io.github.xerootg.gemstone.sources.subsonic.SubsonicAuth
import io.github.xerootg.gemstone.sources.subsonic.SubsonicClient
import io.github.xerootg.gemstone.sources.subsonic.SubsonicSignIn
import io.github.xerootg.gemstone.sources.subsonic.SubsonicSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.security.SecureRandom

/**
 * Every place music and video come from: the phone itself, the podcasts subscribed to by feed
 * address ([feeds]), one source per saved account, and the catalogues switched on in settings
 * ([switched]), which join the marketplace after the accounts. Screens
 * read [library], which merges them all; settings add and remove accounts here, and each
 * change rebuilds the list of sources, which tells the library to ask again. Each kind of
 * account has one entry in [makers]; nothing else here knows what kind of server it talks to.
 *
 * Opening a saved sign-in reads the phone's key store, which can be slow, so the servers are
 * built off the main thread: the phone's own music is there at once and the servers join it.
 */
class Sources(
    private val local: MediaSource,
    val feeds: FeedSource,
    private val store: AccountStore,
    http: OkHttpClient,
    private val clientInfo: JellyfinClientInfo,
    /** The catalogues switched on now, for pages that list where music can come from. */
    val switched: StateFlow<List<SwitchedCatalogue>> = MutableStateFlow(emptyList()),
    /** The outboxes places in books wait in to be written to their server, one per account identity; none kept when null. */
    private val placeOutboxes: Outboxes<WaitingPlace>? = null,
    /** Where each account's answers to its reads are kept, a folder per account, to show while its server cannot be reached; none kept when null. */
    private val answersDir: File? = null,
    /**
     * Lets go, before the sources are built again, everything else still waiting to be sent as an
     * identity whose account has just been signed in as someone else (ratings, say): it returns
     * once nothing of it is on its way, so nothing made as the old identity can go as the new one.
     */
    private val identityGone: suspend (Identity) -> Unit = {},
    /** Lets every resting server be asked again ([io.github.xerootg.gemstone.net.Gate.forgive]), for when the owner asks. */
    private val forgive: () -> Unit = {},
    /**
     * Gives each server its place in the library: by default itself; offline listening wraps it
     * so its lists show what is kept while it cannot be reached. A catalogue keeps no lists of
     * the owner's, so it stands as itself. A wrapper that is [AutoCloseable] is closed once its
     * source leaves the library.
     */
    private val inLibrary: (MediaSource) -> MediaSource = { it },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Every server's sign-ins and calls follow redirects with their sign-in only on the same server;
    // a client that wants no answer from elsewhere at all narrows this further.
    private val http = http.signInStaysHome()

    // How to make a source for each kind of account, from the account and its opened sign-in.
    private val makers: Map<String, (Account, String?) -> ServerSource?> = mapOf(
        Account.SUBSONIC to ::subsonic,
        Account.JELLYFIN to ::jellyfin,
        Account.AUDIOBOOKSHELF to ::audiobookshelf,
        Account.GPODDER to ::gpodder,
        Account.IMMICH to ::immich,
    )

    // The account each source was made for, so a changed account gets a new source.
    private val built = HashMap<String, Pair<Account, ServerSource>>()

    // What each source in the library stands as there, made once per source.
    private val placed = HashMap<MediaSource, MediaSource>()
    private val entries = MutableStateFlow(phone())
    private val _servers = MutableStateFlow<Map<String, ServerSource>>(emptyMap())

    /** All sources as one; what the music screens and the player use. The phone keeps the ratings no other source does. */
    val library = CombinedSource(entries, phone = local)

    val accounts: StateFlow<List<Account>> = store.accounts

    /** Each saved account's source by account id, for showing how it is doing. */
    val servers: StateFlow<Map<String, ServerSource>> = _servers

    private val _market = MutableStateFlow<List<MarketProvider>>(emptyList())

    /** What each saved account offers the marketplace, in the accounts' order, under its label, then each switched catalogue. */
    val market: StateFlow<List<MarketProvider>> = _market

    private val _ready = MutableStateFlow(false)

    private val _identities = MutableStateFlow<Set<Identity>>(emptySet())

    /**
     * Who each saved account is ([identityOf]), once the sources have been built: what waits to
     * be sent is only ever sent as one of these, and whatever waited for any other is let go.
     */
    val identities: StateFlow<Set<Identity>> = _identities

    /**
     * Whether the saved accounts' sources have been built at least once, so a page laid out by
     * what the sources list can wait for that rather than change its layout under the owner.
     */
    val ready: StateFlow<Boolean> = _ready

    /**
     * Goes up when covers may have changed, so remembered ones are dropped: the phone's music
     * changing, an account signing in or out, or a source joining or leaving the library (a
     * catalogue switched on, whose covers were missing while it was off). A server recovering
     * does not count, nor a place in an episode changing.
     */
    val coversChanged: Flow<Unit> = merge(local.revision.drop(1), store.accounts.drop(1), library.names.drop(1)).map { }

    /** The covers that changed one by one, by artwork, so only those remembered are dropped: a podcast feed giving a show or an episode a new picture. */
    val coversReplaced: Flow<Set<String>> = feeds.pictureChanges

    // One per account and identity, shared by every source made for it, by folder name. Made
    // before the build below is launched, which may reach it at once on another thread.
    private val answers = HashMap<String, SavedAnswers>()

    init {
        // Built once at the start, and again whenever a catalogue is switched on or off, so it
        // joins or leaves the library and the marketplace at once.
        scope.launch { switched.collect { rebuild() } }
        // Saved answers of an account no longer there, or no longer who it was (restored
        // settings, an earlier version's folders), go.
        answersDir?.let { dir -> scope.launch(Dispatchers.IO) { sweepAnswers(dir, store.accounts.value) } }
    }

    /**
     * Signs in to a Subsonic server and, when that works, saves the account (replacing the one
     * with [id], or adding a new one) with only what the sign-in proved: a token, a key, or the
     * password where the server takes nothing else. Null when it worked, otherwise the one line
     * that says why not. [secret] is not kept anywhere else.
     */
    suspend fun signInSubsonic(id: String?, address: String, user: String, secret: String, useKey: Boolean): String? {
        return when (val result = SubsonicSignIn.signIn(http, address, user, secret, useKey)) {
            is SignIn.Refused -> result.line
            is SignIn.Done -> save(id, Account.SUBSONIC, result.address, user, result.label) {
                SubsonicClient.json.encodeToString(SubsonicAuth.serializer(), result.auth)
            }
        }
    }

    /**
     * Signs in to a Jellyfin server and, when that works, saves the account with the access token
     * the password was exchanged for; the password is not kept anywhere. Signing in again to a
     * saved account keeps its device id, so the server replaces the old session rather than
     * listing a second device. Null when it worked, otherwise the one line that says why not.
     */
    suspend fun signInJellyfin(id: String?, address: String, user: String, password: String): String? {
        val deviceId = withContext(Dispatchers.IO) { id?.let { jellyfinAuth(store.secret(it)) }?.deviceId } ?: newDeviceId()
        return when (val result = JellyfinSignIn.signIn(http, clientInfo, deviceId, address, user, password)) {
            is JellyfinSignInResult.Refused -> result.line
            is JellyfinSignInResult.Done -> save(id, Account.JELLYFIN, result.address, user, result.label) {
                JellyfinClient.json.encodeToString(JellyfinAuth.serializer(), result.auth)
            }
        }
    }

    /**
     * Signs in to an Audiobookshelf server and, when that works, saves the account with the
     * tokens the password was exchanged for, or with the API key; the password is not kept
     * anywhere. Signing in again to a saved account keeps its device id, so the server sees the
     * same phone. Null when it worked, otherwise the one line that says why not.
     */
    suspend fun signInAudiobookshelf(id: String?, address: String, user: String, secret: String, useKey: Boolean): String? {
        val deviceId = withContext(Dispatchers.IO) { id?.let { absAuth(store.secret(it)) }?.deviceId } ?: newDeviceId()
        return when (val result = AbsSignIn.signIn(http, address, user, secret, useKey, deviceId)) {
            is AbsSignInResult.Refused -> result.line
            is AbsSignInResult.Done -> {
                // The sign-in this one replaces, still holding its own tokens.
                val replaced = id?.let { _servers.value[it] }
                // A key says nothing of whose it is, so the account is named by who the server says
                // it belongs to; when it does not say, a key signed in again may be another user's,
                // and what waited for the account before is let go.
                save(id, Account.AUDIOBOOKSHELF, result.address, result.user ?: user, result.label, unsureWho = useKey && result.user == null) {
                    AbsClient.json.encodeToString(AbsAuth.serializer(), result.auth)
                }.also { refused ->
                    // Its refresh token would otherwise stay live on the server until it runs out.
                    if (refused == null) replaced?.let { scope.launch { it.signOut() } }
                }
            }
        }
    }

    /**
     * Signs in to a gpodder sync server and, when that works, saves the account with the
     * password sealed (the API signs every call with it and has no lasting token to keep
     * instead) and the device name this phone syncs as. One sync account at a time: two would
     * pull the subscriptions two ways. Null when it worked, otherwise the one line that says why not.
     */
    suspend fun signInGpodder(id: String?, address: String, user: String, password: String, deviceName: String): String? {
        if (id == null && store.accounts.value.any { it.kind == Account.GPODDER }) return ONE_SYNC
        return when (val result = GpodderSignIn.signIn(http, address, user, password, deviceName)) {
            is GpodderSignInResult.Refused -> result.line
            is GpodderSignInResult.Done -> save(id, Account.GPODDER, result.address, user, result.label, deviceName.trim()) {
                GpodderClient.json.encodeToString(GpodderAuth.serializer(), result.auth)
            }
        }
    }

    /**
     * Signs in to an Immich server with an API key and, when the server takes it, saves the
     * account with the key sealed. One Immich server at a time, as the pictures page shows one
     * library. Null when it worked, otherwise the one line that says why not.
     */
    suspend fun signInImmich(id: String?, address: String, key: String): String? {
        if (id == null && store.accounts.value.any { it.kind == Account.IMMICH }) return ONE_IMMICH
        return when (val result = ImmichSignIn.signIn(http, address, key)) {
            is ImmichSignInResult.Refused -> result.line
            is ImmichSignInResult.Done -> save(id, Account.IMMICH, result.address, result.user, IMMICH_LABEL) { key.trim() }
        }
    }

    // Saves a proven sign-in as the account [id] (or a new one) and builds its source again.
    private suspend fun save(id: String?, kind: String, address: HttpUrl, user: String, named: String, device: String = "", unsureWho: Boolean = false, secret: () -> String): String? =
        withContext(Dispatchers.IO) {
            val accountId = id ?: newId(kind)
            // Two servers that call themselves the same need telling apart.
            val taken = store.accounts.value.any { it.id != accountId && it.label == named }
            val label = if (taken) "$named (${address.host})" else named
            val account = Account(accountId, kind, address.toString(), user, label, device)
            val before = store.accounts.value.firstOrNull { it.id == accountId }
            try {
                store.save(account, secret())
            } catch (e: Exception) {
                // The key store can refuse (locked, reset, or broken on some phones).
                Log.w(TAG, "cannot seal the sign-in: ${e.javaClass.simpleName}")
                return@withContext CANNOT_SAVE
            }
            // The source of the sign-in before goes first, so nothing it still reads is kept after.
            forget(account.id)
            // A new sign-in may be to another server: nothing saved from before stands for it.
            dropAnswers(account.id)
            // What waits goes only as the server and user it was made under; signing in again to
            // the same one keeps it. Another identity's outboxes are let go before the sources are
            // built again, each once nothing of it is on its way: the old source is closed above,
            // and the new one is only built after.
            if (before != null && (unsureWho || identityOf(before) != identityOf(account))) {
                val gone = identityOf(before)
                placeOutboxes?.retire(gone)
                identityGone(gone)
            }
            rebuild()
            null
        }

    /** Signs out of the account: forgets it and its sign-in on this phone, and any change still waiting for it. */
    fun remove(id: String) {
        val source = _servers.value[id]
        store.remove(id)
        scope.launch {
            // The source goes first, so nothing it still reads or sends is kept after.
            forget(id)
            dropAnswers(id)
            rebuild()
            // After it is gone from the phone, so a slow server does not hold the list up.
            source?.signOut()
        }
    }

    /** Asks servers that were in trouble, or not asked for a while, again; call when the app comes back. */
    fun refresh() {
        _servers.value.values.forEach(ServerSource::refresh)
    }

    /** Asks every server in trouble again at once, and the feeds when none could be read; the owner tapped a line saying something could not be read. */
    fun retry() {
        forgive()
        _servers.value.values.forEach(ServerSource::retry)
        if (feeds.access.value.trouble != null) feeds.freshen(Shelf.Podcasts, force = true)
    }

    /** Has every server send what waited on the phone for it; see [ServerSource.sendWaiting]. */
    fun sendWaiting() {
        _servers.value.values.forEach(ServerSource::sendWaiting)
    }

    // Publishes inside the lock, so two rebuilds racing cannot leave the older list in place.
    private fun rebuild() = synchronized(built) {
        val accounts = store.accounts.value
        val ids = accounts.mapTo(HashSet()) { it.id }
        built.keys.filter { it !in ids }.forEach(::forget)
        val servers = accounts.mapNotNull { account ->
            val kept = built[account.id]?.takeIf { it.first == account }?.second
            if (kept == null) forget(account.id)
            (kept ?: create(account))?.also { built[account.id] = account to it }?.let { LabelledSource(place(it), account.label, identityOf(account)) }
        }
        _servers.value = built.mapValues { it.value.second }
        val catalogues = switched.value
        _market.value = accounts.mapNotNull { account -> built[account.id]?.second?.market(account.label) } + catalogues.map { it.provider }
        entries.value = phone() + servers + catalogues.map { LabelledSource(it.source, it.label) }
        val there = entries.value.mapTo(HashSet()) { it.source }
        placed.entries.removeAll { (_, stands) -> (stands !in there).also { gone -> if (gone) (stands as? AutoCloseable)?.close() } }
        val identities = accounts.mapTo(HashSet(), ::identityOf)
        // Every outbox of places on the phone whose account is gone, or now someone else, goes.
        placeOutboxes?.keepOnly(identities) { true }
        _identities.value = identities
        _ready.value = true
    }

    /**
     * Who the account that the source named [source] belongs to is, as the library lists its
     * source now; null for a source that is not a saved account. Read from the same list ratings
     * are sent through, not from the accounts as saved: while an account is being signed in
     * again, its old source is still listed under its old identity until the new one replaces
     * it, so nothing is ever written as the new identity through the old source.
     */
    fun identityOf(source: String): Identity? = library.identityOf(source)

    // Kept in a folder named by the account and who it is ([answersFolder]), so an account whose
    // server or user changed, by the owner or by restored settings, never reads another's.
    private fun answersOf(account: Account): SavedAnswers? =
        answersDir?.let { dir ->
            val name = answersFolder(account)
            synchronized(answers) { answers.getOrPut(name) { SavedAnswers(HashedFiles(File(dir, name), SavedAnswers.LIMIT_BYTES)) } }
        }

    // Lets every answer saved for account [id] go, as whoever it was; a read still on its way
    // cannot put one back. Folders of identities no account has now go too.
    private fun dropAnswers(id: String) {
        val dir = answersDir ?: return
        synchronized(answers) { answers.filterKeys { answersFolderOf(it) == id }.values.forEach(SavedAnswers::clear) }
        sweepAnswers(dir, store.accounts.value)
    }

    private fun placesOf(account: Account) = placeOutboxes?.of(identityOf(account))

    private fun place(source: MediaSource): MediaSource = placed.getOrPut(source) { inLibrary(source) }

    // Drops the source made for account [id], if any, so the next rebuild makes it afresh.
    private fun forget(id: String) = synchronized(built) { built.remove(id)?.second?.close() }

    // A sign-in that cannot be opened leaves the source signed out, not missing.
    private fun create(account: Account): ServerSource? = makers[account.kind]?.invoke(account, store.secret(account.id))

    private fun subsonic(account: Account, secret: String?): ServerSource? {
        val base = account.address.toHttpUrlOrNull() ?: return null
        val auth = secret?.let {
            try {
                SubsonicClient.json.decodeFromString(SubsonicAuth.serializer(), it)
            } catch (e: Exception) {
                null
            }
        }
        return SubsonicSource(account.id, SubsonicClient(http, base, auth, answersOf(account)), warn = { Log.w("SubsonicSource", it) })
    }

    private fun jellyfin(account: Account, secret: String?): ServerSource? {
        val base = account.address.toHttpUrlOrNull() ?: return null
        val auth = jellyfinAuth(secret)
        // Signed out, there are no calls to make, so the device id only has to be well formed.
        val client = JellyfinClient(http, base, clientInfo, auth?.deviceId ?: newDeviceId(), auth, answersOf(account))
        return JellyfinSource(account.id, client, { PhoneCodecs.probed }, warn = { Log.w("JellyfinSource", it) })
    }

    private fun audiobookshelf(account: Account, secret: String?): ServerSource? {
        val base = account.address.toHttpUrlOrNull() ?: return null
        // Each renewed token is sealed away again at once: the server takes a refresh token only once.
        // Only over the sign-in this source holds, so a newer sign-in saved meanwhile stays.
        var holding = secret
        val renewed: (AbsAuth) -> Unit = { auth ->
            try {
                val next = AbsClient.json.encodeToString(AbsAuth.serializer(), auth)
                holding?.let { store.reseal(account.id, it, next) }
                holding = next
            } catch (e: Exception) {
                Log.w(TAG, "cannot seal the renewed sign-in: ${e.javaClass.simpleName}")
            }
        }
        val client = AbsClient(http, base, absAuth(secret), renewed, answersOf(account), System::currentTimeMillis)
        return AudiobookshelfSource(account.id, client, AbsDevice(clientInfo.version, clientInfo.device), warn = { Log.w("AudiobookshelfSource", it) }, places = placesOf(account))
    }

    private fun gpodder(account: Account, secret: String?): ServerSource? {
        val base = account.address.toHttpUrlOrNull() ?: return null
        val auth = secret?.let {
            try {
                GpodderClient.json.decodeFromString(GpodderAuth.serializer(), it)
            } catch (e: Exception) {
                null
            }
        }
        val client = auth?.let { GpodderClient(http, base, account.user, it.password, it.device) }
        return GpodderSource(account.id, client, feeds, account.device.ifEmpty { auth?.device.orEmpty() }, warn = { Log.w("GpodderSource", it) })
    }

    private fun immich(account: Account, secret: String?): ServerSource? {
        val base = account.address.toHttpUrlOrNull() ?: return null
        return ImmichSource(account.id, secret?.let { ImmichClient(http, base, it, answersOf(account)) })
    }

    // The sources that are always there: the phone's own media and the feeds subscribed to on it.
    private fun phone() = listOf(LabelledSource(local, LOCAL_LABEL), LabelledSource(feeds, FeedSource.LABEL))

    private fun absAuth(secret: String?): AbsAuth? = secret?.let {
        try {
            AbsClient.json.decodeFromString(AbsAuth.serializer(), it)
        } catch (e: Exception) {
            null
        }
    }

    private fun jellyfinAuth(secret: String?): JellyfinAuth? = secret?.let {
        try {
            JellyfinClient.json.decodeFromString(JellyfinAuth.serializer(), it)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val LOCAL_LABEL = "this phone"
        const val CANNOT_SAVE = "the sign-in worked, but this phone could not store it safely: try again"
        const val ONE_SYNC = "only one podcast sync account at a time: sign out of the one there first"
        const val ONE_IMMICH = "only one immich server at a time: sign out of the one there first"
        private const val IMMICH_LABEL = "immich"
        private const val TAG = "Sources"

        /** The folder an account's saved answers are kept in: the account's id, then who it is. */
        fun answersFolder(account: Account) = "${account.id}-${identityOf(account).fileKey}"

        // The account id a folder of saved answers belongs to.
        private fun answersFolderOf(name: String) = name.substringBeforeLast('-')

        /**
         * Lets go every folder of saved answers in [dir] that no account in [accounts] keeps now,
         * as it is now: an account gone, or signed in as someone else, here or by restored settings.
         */
        fun sweepAnswers(dir: File, accounts: List<Account>) {
            val keep = accounts.mapTo(HashSet(), ::answersFolder)
            dir.listFiles()?.filter { it.isDirectory && it.name !in keep }?.forEach { it.deleteRecursively() }
        }

        /** Who [account] is: its server, its user there, and the account itself. */
        fun identityOf(account: Account) = Identity(account.address, account.user, account.id)

        /** A new account's id, which is also its source name: no colons, unique enough for one phone. */
        fun newId(kind: String, random: SecureRandom = SecureRandom()): String =
            kind + "-" + SubsonicAuth.hex(ByteArray(4).also(random::nextBytes))

        /** A device id for a new sign-in: the server ties the token to it. */
        fun newDeviceId(random: SecureRandom = SecureRandom()): String = SubsonicAuth.hex(ByteArray(16).also(random::nextBytes))
    }
}
