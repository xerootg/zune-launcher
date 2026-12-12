package io.github.xerootg.gemstone

import android.app.Application
import android.os.Build
import android.os.LocaleList
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.util.Xml
import io.github.xerootg.gemstone.data.AppChoices
import io.github.xerootg.gemstone.contacts.ContactApps
import io.github.xerootg.gemstone.data.AppShortcuts
import io.github.xerootg.gemstone.automation.ActionHttp
import io.github.xerootg.gemstone.automation.Automation
import io.github.xerootg.gemstone.automation.PhoneNetworks
import io.github.xerootg.gemstone.automation.homeassistant.PhoneHaApp
import io.github.xerootg.gemstone.automation.commands.LinkOpener
import io.github.xerootg.gemstone.automation.commands.Openers
import io.github.xerootg.gemstone.automation.commands.PhoneShortcuts
import io.github.xerootg.gemstone.automation.commands.ShortcutOpener
import io.github.xerootg.gemstone.automation.commands.TaskerOpener
import io.github.xerootg.gemstone.backup.Applied
import io.github.xerootg.gemstone.backup.PreferenceFile
import io.github.xerootg.gemstone.backup.SettingsBackup
import io.github.xerootg.gemstone.backup.settingsBackup
import io.github.xerootg.gemstone.calendar.CalendarRepo
import io.github.xerootg.gemstone.chats.ChatLinks
import io.github.xerootg.gemstone.chats.HomeChatPins
import io.github.xerootg.gemstone.data.AppsRepo
import io.github.xerootg.gemstone.data.ContactsRepo
import io.github.xerootg.gemstone.data.OwnFonts
import io.github.xerootg.gemstone.data.Pin
import io.github.xerootg.gemstone.data.PinQueue
import io.github.xerootg.gemstone.data.Prefs
import io.github.xerootg.gemstone.data.StoredFiles
import io.github.xerootg.gemstone.earbuds.Earbuds
import io.github.xerootg.gemstone.earbuds.EarbudsKeys
import io.github.xerootg.gemstone.keep.GoogleAuth
import io.github.xerootg.gemstone.keep.KeepAccount
import io.github.xerootg.gemstone.keep.KeepApi
import io.github.xerootg.gemstone.keep.KeepLists
import io.github.xerootg.gemstone.keep.NoAlpnHttps
import io.github.xerootg.gemstone.keep.phoneSessionTickets
import io.github.xerootg.gemstone.media.ArtistLookups
import io.github.xerootg.gemstone.media.Artwork
import io.github.xerootg.gemstone.media.CombinedSource
import io.github.xerootg.gemstone.media.LocalMediaSource
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.Mixes
import io.github.xerootg.gemstone.media.Playback
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.motion.TiltSensor
import io.github.xerootg.gemstone.music.RatingSaver
import io.github.xerootg.gemstone.navigation.PlaceStore
import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.HomeServers
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.net.PhoneNetwork
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.net.internetOnly
import io.github.xerootg.gemstone.net.sendWaitingNowAndThen
import io.github.xerootg.gemstone.net.whenBack
import io.github.xerootg.gemstone.email.MailAccounts
import io.github.xerootg.gemstone.email.MailApp
import io.github.xerootg.gemstone.email.namedAccounts
import io.github.xerootg.gemstone.data.NotificationService
import io.github.xerootg.gemstone.offline.KeptFallback
import io.github.xerootg.gemstone.offline.Offline
import io.github.xerootg.gemstone.pictures.FullPictures
import io.github.xerootg.gemstone.pictures.PictureShare
import io.github.xerootg.gemstone.pictures.Pictures
import io.github.xerootg.gemstone.scrobbling.ClientInfo
import io.github.xerootg.gemstone.scrobbling.ListenQueue
import io.github.xerootg.gemstone.scrobbling.ScrobbleSettings
import io.github.xerootg.gemstone.scrobbling.Scrobbling
import io.github.xerootg.gemstone.sources.AccountStore
import io.github.xerootg.gemstone.sources.CatalogueSwitch
import io.github.xerootg.gemstone.sources.KeystoreSecretBox
import io.github.xerootg.gemstone.sources.PreferenceValues
import io.github.xerootg.gemstone.sources.Sources
import io.github.xerootg.gemstone.sources.feeds.FeedFetcher
import io.github.xerootg.gemstone.sources.feeds.FeedParser
import io.github.xerootg.gemstone.sources.feeds.FeedSource
import io.github.xerootg.gemstone.sources.feeds.FeedStore
import io.github.xerootg.gemstone.sources.feeds.FileBlobs
import io.github.xerootg.gemstone.sources.fdroid.ApkInstaller
import io.github.xerootg.gemstone.sources.fdroid.CatalogueFetcher
import io.github.xerootg.gemstone.sources.fdroid.CatalogueStore
import io.github.xerootg.gemstone.sources.fdroid.Device
import io.github.xerootg.gemstone.sources.fdroid.FdroidMarket
import io.github.xerootg.gemstone.sources.fdroid.IndexParser
import io.github.xerootg.gemstone.sources.fdroid.PhoneApps
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClientInfo
import io.github.xerootg.gemstone.sources.sameServerOnly
import io.github.xerootg.gemstone.sources.sourceHttpClient
import io.github.xerootg.gemstone.sources.audiobookshelf.WaitingPlace
import io.github.xerootg.gemstone.sources.youtube.YouTubeVideos
import io.github.xerootg.gemstone.sources.youtube.youTubeVideos
import io.github.xerootg.gemstone.sources.ytmusic.YtMusicAccount
import io.github.xerootg.gemstone.sources.ytmusic.YtMusicSource
import io.github.xerootg.gemstone.sources.ytmusic.clearBrowserData
import io.github.xerootg.gemstone.sources.ytmusic.clearBrowserDataLeftBehind
import io.github.xerootg.gemstone.sources.ytmusic.ytMusicAccount
import io.github.xerootg.gemstone.sources.ytmusic.ytMusicCatalogue
import io.github.xerootg.gemstone.todo.TodoSource
import io.github.xerootg.gemstone.todo.vikunja.Held
import io.github.xerootg.gemstone.nextcloud.Nextcloud
import io.github.xerootg.gemstone.nextcloud.NextcloudAccount
import io.github.xerootg.gemstone.nextcloud.NextcloudCalls
import io.github.xerootg.gemstone.nextcloud.NextcloudCleanup
import io.github.xerootg.gemstone.nextcloud.NextcloudClient
import io.github.xerootg.gemstone.nextcloud.NextcloudWaiting
import io.github.xerootg.gemstone.todo.vikunja.Vikunja
import io.github.xerootg.gemstone.todo.vikunja.VikunjaAccount
import io.github.xerootg.gemstone.todo.vikunja.VikunjaApi
import io.github.xerootg.gemstone.updates.LauncherUpdates
import io.github.xerootg.gemstone.updates.onUnmeteredNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class GemApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var apps: AppsRepo
        private set

    /**
     * The owner's own font files, kept in no-backup storage as they are theirs, not settings.
     * Made when first asked for, so a start for a service alone never touches them.
     */
    val ownFonts by lazy { OwnFonts(File(noBackupFilesDir, "fonts")) }

    /** Other apps' shortcuts, which only the home app can read. */
    lateinit var shortcuts: AppShortcuts
        private set
    lateinit var contacts: ContactsRepo
        private set

    /** The ways messaging apps reach each contact, read from the same contacts. */
    lateinit var contactApps: ContactApps
        private set

    /** The phone's calendar, read while access is allowed. */
    lateinit var calendar: CalendarRepo
        private set

    /** Where the calendar's to-do comes from: none until a to-do source is signed in to. */
    val todo = MutableStateFlow<TodoSource?>(null)

    /** The owner's optional Google Keep sign-in, and the notes and checklists read with it for the calendar's lists. */
    lateinit var keepAccount: KeepAccount
        private set
    lateinit var keepLists: KeepLists
        private set

    /** The owner's Vikunja account, the calendar's to-do source once signed in. */
    lateinit var vikunja: Vikunja
        private set

    // The owner's own servers: the media servers, Vikunja and Nextcloud, each added as it is made.
    private val homeServers = HomeServers()

    /** The owner's Nextcloud account, and the client the Nextcloud features call with it. */
    lateinit var nextcloud: Nextcloud
        private set

    /** The places saved for directions. */
    lateinit var places: PlaceStore
        private set

    /** The mail accounts on the email page. */
    lateinit var mail: MailAccounts
        private set
    lateinit var localMedia: LocalMediaSource
        private set
    lateinit var artwork: Artwork
        private set

    /** Actions: a Home Assistant server's scenes and locks, web hooks, Tasker tasks, app shortcuts and links. */
    lateinit var automation: Automation
        private set

    /** The conversations the owner pinned by their links, kept sealed. */
    lateinit var chatLinks: ChatLinks
        private set

    /** The phone's music and videos and every signed-in server; see [library]. */
    lateinit var sources: Sources
        private set

    /** Every source as one: what the music and video screens and the player read. */
    val library: CombinedSource get() = sources.library

    /** F-Droid's official repository, the marketplace's app catalogue. */
    lateinit var fdroid: FdroidMarket
        private set

    /** Whether a newer release of the launcher itself is out. */
    lateinit var launcherUpdates: LauncherUpdates
        private set

    /** What hands F-Droid's apps to the phone's installer, and hears its answers. */
    lateinit var apkInstaller: ApkInstaller
        private set

    /**
     * Every catalogue the marketplace shows, in order: what the signed-in servers offer, the
     * catalogues switched on in settings, then F-Droid. The marketplace screens take each as it is.
     */
    lateinit var market: StateFlow<List<MarketProvider>>
        private set

    /** What the catalogues said of the artists whose pages were opened, kept in memory while the app runs. */
    val artistLookups = ArtistLookups()

    /** The owner's optional sign-in to YouTube Music and YouTube videos, kept while the app runs whether they are on or off. */
    lateinit var ytMusicAccount: YtMusicAccount
        private set

    /** YouTube video browsing (subscriptions, channels, search) for the videos section. */
    lateinit var youTubeVideos: YouTubeVideos
        private set

    /** The Immich account's pictures, and the folders opened lately. */
    lateinit var pictures: Pictures
        private set

    /** Hands a picture to the share sheet. */
    lateinit var pictureShare: PictureShare
        private set

    /** Pictures at full size, for the viewer once zoomed in. */
    lateinit var fullPictures: FullPictures
        private set

    /** How far the phone's network reaches; every network call checks it first. */
    lateinit var network: PhoneNetwork
        private set

    /** The one gate every request passes; see [Gate]. */
    lateinit var gate: Gate
        private set

    /** Listens only while the activity is in front and asks for it. */
    lateinit var tilt: TiltSensor
        private set

    /** Saves the ratings the owner sets, outliving the screen each was set on. */
    lateinit var ratingSaver: RatingSaver
        private set

    /** The ListenBrainz account, the choices of what is reported, and the listens waiting to be sent. */
    lateinit var scrobbling: Scrobbling
        private set

    /** What plays is cached, and what the owner keeps stays on the phone; the player loads through it. */
    lateinit var offline: Offline
        private set

    /** Connects to the playback service on first use, not at startup. */
    lateinit var playback: Playback
        private set

    /** Starts mixes on the owner's tap, and keeps the one playing going as its end nears. */
    lateinit var mixes: Mixes
        private set

    /** AirPods and Beats while one is connected; nothing listens otherwise. */
    lateinit var earbuds: Earbuds
        private set

    /** Exporting every setting to a file sealed with a passphrase, and importing one. */
    lateinit var backup: SettingsBackup
        private set

    /** How an import waiting ended at this start, for the backup page to say; null when none waited. */
    var imported: Applied? = null
        private set
    private var importedShown = false

    /** Whether the backup page should open to say how the import ended: true once a start. */
    fun showImported(): Boolean = (imported != null && !importedShown).also { importedShown = true }

    override fun onCreate() {
        super.onCreate()
        // One box for every sealed secret, the backup's too: it makes its key on first use, under one lock.
        val secrets = KeystoreSecretBox()
        // An import waiting is written before anything reads a setting, so every part starts
        // from the imported ones. One that cannot be written stays, to be tried at the next start.
        backup = settingsBackup(this, secrets)
        // Kept outside backups, as it only repeats what the pins on home say for this install.
        // Its writes go one at a time off the main thread, so a start never waits on the disk.
        waitingToPin = PinQueue(
            FileBlobs(File(noBackupFilesDir, "pins")),
            ::canPin,
            ::tellPinned,
            Dispatchers.IO.limitedParallelism(1).asExecutor(),
        ) { Log.w("PinQueue", it) }
        imported = try {
            // Pins on home belong to each launcher, so imported shortcut pins are told to the
            // system as this launcher's own, once it is the home app and the chosen ones are read.
            // They are queued before the import is let go, so no start can lose them. The chosen
            // ones' apps are told at every start anyway, when their list is first read.
            backup.applyStaged {
                waitingToPin.addAllNow(Prefs.shortcutApps(getSharedPreferences(StoredFiles.SETTINGS, MODE_PRIVATE)))
                // The mail apps' ids belong to this phone's accounts, not the imported ones, which
                // may share their keys: kept, one would open, or write from, this phone's account
                // under an imported row's name. Committed now, before the import is let go; one
                // that cannot be written throws, so the import stays waiting for the next start.
                PreferenceFile(getSharedPreferences(StoredFiles.MAIL_IDS, MODE_PRIVATE)).replace(emptyMap())
            }
        } catch (e: Exception) {
            Log.w("SettingsBackup", "an import waiting could not be written: ${e.javaClass.simpleName}")
            Applied.Retrying
        }
        prefs = Prefs(this)
        // An app uninstalled from the owner's own profile takes its accounts' ids with it too.
        apps = AppsRepo(this, prefs.appNames) { pkg, serial ->
            prefs.forgetApp(pkg, serial)
            if (serial == getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())) mail.forgetApp(pkg)
        }
        shortcuts = AppShortcuts(this)
        contacts = ContactsRepo(this)
        contactApps = ContactApps(this)
        calendar = CalendarRepo(this).also { it.refresh() }
        // Beside the other settings, so the places go wherever the phone's backup takes those.
        places = PlaceStore(PreferenceValues(getSharedPreferences(StoredFiles.SETTINGS, MODE_PRIVATE)))
        // Beside them too, and in plain: account names and addresses, never a password or any mail.
        // The apps' ids for those accounts go in a file no backup takes.
        mail = MailAccounts(
            PreferenceValues(getSharedPreferences(StoredFiles.SETTINGS, MODE_PRIVATE)),
            PreferenceValues(getSharedPreferences(StoredFiles.MAIL_IDS, MODE_PRIVATE)),
        )
        // The accounts the mail notifications name join the email page as they appear.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            NotificationService.mail.collect { mail.discover(namedAccounts(it)) }
        }
        localMedia = LocalMediaSource(this)
        network = PhoneNetwork(this)
        // Sign-ins are kept apart from the other settings, so the backup rules can leave them out.
        val sealedPrefs = PreferenceValues(getSharedPreferences(StoredFiles.SIGN_INS, MODE_PRIVATE))
        val accounts = AccountStore(sealedPrefs, secrets)
        // Every call knows the phone's network: none at all fails at once, and the owner's own
        // servers (their hosts read from what is already in memory) stay reachable at home while
        // mobile data carries the internet.
        gate = Gate(network)
        homeServers.add(accounts.accounts) { list -> list.map { it.address } }
        val http = sourceHttpClient(gate, homeServers::hosts)
        // Services only on the internet fail at once while the phone reaches only a local network.
        val internet = http.internetOnly(gate)
        // Every change that must reach a server is written here first, outside backups, one outbox
        // per kind of change and account, and sent from there; see Outbox.
        val waiting = FileBlobs(File(noBackupFilesDir, StoredFiles.WAITING_DIR))
        // Beside the sign-ins, so the backup rules leave the sealed web hooks and commands out with them.
        val openers = Openers(TaskerOpener(this), ShortcutOpener(PhoneShortcuts(shortcuts)), LinkOpener(this))
        automation = Automation(
            accounts,
            sealedPrefs,
            secrets,
            ActionHttp(http),
            openers,
            PhoneNetworks(this),
            // The last scenes and locks read, outside backups: they only repeat what the server says.
            FileBlobs(File(noBackupFilesDir, "automation")),
            PhoneHaApp(this),
        ) { matches ->
            // The pins are screen state, changed on the main thread only.
            withContext(Dispatchers.Main) {
                prefs.pins.filter { it is Pin.Action && matches(it.id) }.forEach(prefs::unpin)
            }
        }
        // Beside the sign-ins, sealed like the links above, as each names a person or a server.
        // Saves and removals run in the application's scope, so a page closing never splits a link from its pin.
        chatLinks = ChatLinks(sealedPrefs, secrets, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), HomeChatPins(prefs))
        // Read once here, off the main thread, so home's pins and the apps' menus find them read.
        CoroutineScope(Dispatchers.IO).launch { chatLinks.load() }
        // Chosen shortcuts are pinned like home's, so one keeps working after its app stops
        // listing it (saved sessions and conversations come and go); one no longer chosen is let go.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            var before = emptySet<String>()
            automation.appShortcuts.store.items.collect { items ->
                if (items == null || automation.appShortcuts.store.unreadable.value) return@collect
                val now = items.map { it.appKey }.toSet()
                // Kept and told as one batch: at most two writes, however many apps.
                waitingToPin.addAll(before + now)
                pinWaiting()
                before = now
            }
        }
        // Servers are told honestly which app and phone are asking.
        val version = packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
        // Subscriptions and places go along when moving to a new phone but never to a cloud
        // backup, as a private feed's address works as a password; the episode lists go in
        // neither, since they can always be read from the feeds again.
        // The state has a folder of its own so the rules can leave out every file kept there:
        // the half-written copies a safe write leaves behind hold the same addresses.
        val feedStore = FeedStore(FileBlobs(File(filesDir, StoredFiles.FEEDS_DIR)), FileBlobs(File(noBackupFilesDir, StoredFiles.FEEDS_DIR)), System::currentTimeMillis)
        val feeds = FeedSource(feedStore, FeedFetcher(http, FeedParser(Xml::newPullParser)), warn = { Log.w("FeedSource", it) })
        // A sign-in the app stopped in the middle of may have left Google's cookies in the browser
        // view: they go before anything else runs.
        clearBrowserDataLeftBehind(this)
        // Its session is sealed beside the servers' sign-ins, so the backup rules leave it out too.
        // The browser view is only ever touched on the main thread.
        ytMusicAccount = ytMusicAccount(
            internet,
            PreferenceValues(getSharedPreferences(StoredFiles.SIGN_INS, MODE_PRIVATE)),
            KeystoreSecretBox(),
            phoneRatings = { localMedia.phoneRatings(YtMusicSource.NAME) },
            clearBrowser = { CoroutineScope(Dispatchers.Main).launch { clearBrowserData(this@GemApp) } },
            musicEnabled = { prefs.ytMusic.value },
        )
        // Its tokens are sealed beside the servers' sign-ins, so the backup rules leave them out too;
        // the notes read with them are kept outside backups, and wiped with the account.
        keepAccount = KeepAccount(
            sealedPrefs,
            secrets,
            // Google's sign-in service turns away a connection that offers ALPN, which OkHttp always does,
            // so it gets a connection of its own that offers none, with session tickets on.
            GoogleAuth(NoAlpnHttps(tune = ::phoneSessionTickets, gate = gate)),
            clearBrowser = { CoroutineScope(Dispatchers.Main).launch { clearBrowserData(this@GemApp) } },
        )
        keepLists = KeepLists(
            keepAccount,
            KeepApi(internet),
            FileBlobs(File(noBackupFilesDir, StoredFiles.KEEP_NOTES_DIR)),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            outboxes = Outboxes(waiting, "keep", Boolean.serializer()),
        )
        // Opened once here, after the lists listen for a sign-out, so every page finds it settled.
        CoroutineScope(Dispatchers.IO).launch { keepAccount.open() }
        // Its session is sealed beside the servers' sign-ins, so the backup rules leave it out too;
        // the tasks read with it are kept outside backups and the export, and go with a sign-out.
        // The JWT never follows a redirect to another host, and sign-ins, renewals and changes are sent once.
        val vikunjaHttp = ActionHttp(http.sameServerOnly())
        vikunja = Vikunja(
            VikunjaAccount(sealedPrefs, secrets),
            VikunjaApi(vikunjaHttp.read, vikunjaHttp.send),
            FileBlobs(File(noBackupFilesDir, StoredFiles.VIKUNJA_DIR)),
            Outboxes(waiting, "vikunja", Held.serializer()),
            System::currentTimeMillis,
        )
        homeServers.add(vikunja.account.state) { state ->
            listOf(
                when (state) {
                    is VikunjaAccount.State.SignedIn -> state.server
                    is VikunjaAccount.State.SignedOut -> state.server
                },
            )
        }
        // The to-do source while there is an account, signed in or waiting to sign in again, so the
        // pages show its tasks and the line saying why they are not current.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            vikunja.account.state.collect { state ->
                val signedOutFully = state is VikunjaAccount.State.SignedOut && state.server == null
                todo.value = if (signedOutFully) null else vikunja.todo
                vikunja.todo.accountChanged()
            }
        }
        // Its app password is sealed beside the servers' sign-ins, so the backup rules leave it out
        // too; it never follows a redirect to another host, and the sign-in's answer is asked once.
        // A sign-in waiting is kept there as well, so one the phone cut off by closing the
        // launcher while the owner was in the browser is picked up again as it starts, and so is
        // the list of app passwords still to be deleted at a server.
        // Written durably: a grant collected is the server's only copy of that app password, and
        // a sign-out offline must not come back after an abrupt close. The actor runs off the main thread.
        val nextcloudPrefs = PreferenceValues(getSharedPreferences(StoredFiles.SIGN_INS, MODE_PRIVATE), durable = true)
        nextcloud = Nextcloud(
            NextcloudAccount(nextcloudPrefs, secrets),
            NextcloudWaiting(nextcloudPrefs, secrets),
            NextcloudCleanup(nextcloudPrefs, secrets),
            NextcloudClient(NextcloudCalls(http)),
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            // Time since boot, so changing the phone's clock neither stretches nor cuts the sign-in's wait.
            SystemClock::elapsedRealtime,
            System::currentTimeMillis,
        )
        homeServers.add(nextcloud.account.state) { state ->
            listOf(
                when (state) {
                    is NextcloudAccount.State.SignedIn -> state.server
                    is NextcloudAccount.State.SignedOut -> state.server
                },
            )
        }
        // Made only while switched on in settings, so while off nothing is ever asked of the service.
        val switches = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ytMusic = CatalogueSwitch(prefs.ytMusic, switches) { ytMusicCatalogue(internet, ytMusicAccount) }
        // YouTube lives only on the internet: its calls fail at once over a local network only.
        youTubeVideos = youTubeVideos(internet, ytMusicAccount, prefs.ytVideos)
        // Switching YouTube Music on while already signed in loads its ratings and checks the phone-ratings offer.
        switches.launch {
            prefs.ytMusic.drop(1).collect { on -> if (on) ytMusicAccount.onMusicEnabled() }
        }
        // Switching both YouTube Music and YouTube videos off signs out, however it came about; the settings page asks first.
        switches.launch {
            combine(prefs.ytMusic, prefs.ytVideos) { music, videos -> music || videos }
                .distinctUntilChanged()
                .collect { anyOn -> if (!anyOn) withContext(Dispatchers.IO) { ytMusicAccount.signOutIfSignedIn() } }
        }
        // Before the sources, whose lists fall back on what it keeps; it reads the library only as things load.
        offline = Offline(this, { sources.library }, accounts.accounts.map { list -> list.mapTo(HashSet()) { it.id } }, http, network.reach)
        val ratingOutboxes = Outboxes(waiting, "ratings", Rating.serializer())
        val savedCovers = SavedAnswers(HashedFiles(File(cacheDir, "covers"), COVERS_LIMIT_BYTES))
        sources = Sources(
            localMedia, feeds, accounts, http, JellyfinClientInfo(version, Build.MODEL), ytMusic.catalogues,
            Outboxes(waiting, "places", WaitingPlace.serializer()), File(noBackupFilesDir, StoredFiles.ANSWERS_DIR),
            // Ratings set as an account signed in again as someone else go with it, and so do the
            // saved covers, before its new source is built.
            identityGone = {
                ratingOutboxes.retire(it)
                savedCovers.clear()
            },
            forgive = gate::forgive,
        ) {
            KeptFallback(it, offline.kept, offline.online)
        }
        // The ListenBrainz token sits with the servers' sign-ins, outside backups; the listens
        // waiting hold what was played, so they stay out of backups too.
        val scrobbleSettings = ScrobbleSettings(PreferenceValues(getSharedPreferences(StoredFiles.SCROBBLING, MODE_PRIVATE)), sealedPrefs, secrets)
        scrobbling = Scrobbling(
            scrobbleSettings,
            ListenQueue(FileBlobs(File(noBackupFilesDir, StoredFiles.LISTENS_DIR)), { scrobbleSettings.signedIn.value }),
            http,
            ClientInfo(PLAYER_NAME, version),
        )
        ratingSaver = RatingSaver(
            library,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            retry = sources::retry,
            outboxes = ratingOutboxes,
            identityOf = ::ratingIdentity,
        )
        keepRatingOutboxes(ratingOutboxes)
        artwork = Artwork(this, sources.coversChanged, sources.coversReplaced, library::cover, http, savedCovers, ::coverOwner) { url ->
            // A picture at a plain address is on the internet unless it is on one of the owner's own servers.
            url.toHttpUrlOrNull()?.host?.lowercase()?.let { it !in homeServers.hosts() } ?: true
        }
        forgetCoversOfGoneIdentities(savedCovers)
        pictures = Pictures(sources, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
        fullPictures = FullPictures(http)
        pictureShare = PictureShare(this).also { share -> CoroutineScope(Dispatchers.IO).launch { share.cleanUp() } }
        fdroid = fdroidMarket(internet)
        watchUpdates()
        // Kept beside the other settings: only the newest release's tag and when it was asked.
        launcherUpdates = LauncherUpdates(
            internet,
            PreferenceValues(getSharedPreferences(StoredFiles.UPDATES, MODE_PRIVATE)),
            packageManager.getPackageInfo(packageName, 0).longVersionCode,
            version,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        market = sources.market.map { it + fdroid }.stateIn(CoroutineScope(SupervisorJob() + Dispatchers.Default), SharingStarted.Eagerly, sources.market.value + fdroid)
        playback = Playback(this)
        // The player's queue is read and changed on the main thread.
        mixes = Mixes(market, playback.queue, playback.plays, playback::addToQueue).also {
            it.watch(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), playback.currentIndex)
        }
        // Earbuds' keys go in a file of their own, so the backup rules can leave them out.
        val earbudsKeys = EarbudsKeys(PreferenceValues(getSharedPreferences(StoredFiles.EARBUDS_KEYS, MODE_PRIVATE)), secrets)
        earbuds = Earbuds(this, playback, prefs, earbudsKeys).also { it.start() }
        tilt = TiltSensor(this)
        apps.refresh()
        contacts.refresh()
        // Every time the network comes back (or reaches further) servers that failed are asked
        // again and covers that could not load are tried anew. Changes left waiting by an earlier
        // run go out now if there is a network, then whenever it comes back, and now and then
        // while it stays, for a server that was down while the phone was online. None of it is
        // waited for: the start and every screen go on from what is kept.
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        network.whenBack(main) {
            // A server that rested while the network was elsewhere may answer now.
            gate.forgive()
            sources.retry()
            artwork.reconnected()
        }
        network.sendWaitingNowAndThen(main, SEND_WAITING_EVERY_MS, ::sendWaiting)
        // While any server of the owner's is set up, the local network is asked to stay up even
        // with no way out to the internet, so those servers stay in reach through it.
        main.launch { homeServers.any.collect(network::holdLocal) }
    }

    // Sends every change kept on the phone for want of a network or of its server; each part
    // sends what it still holds, once. Ratings and places wait for the servers to be built, so
    // nothing is sent to a source not there yet.
    private fun sendWaiting() {
        CoroutineScope(Dispatchers.Main.immediate).launch {
            sources.ready.first { it }
            ratingSaver.sendWaiting()
            sources.sendWaiting()
        }
        keepLists.sendWaiting()
        CoroutineScope(Dispatchers.IO).launch { vikunja.todo.sendWaiting() }
    }

    // Apps whose pins changed while they could not be told; told once they can be, at this
    // start or a later one.
    private lateinit var waitingToPin: PinQueue

    /**
     * Tells the system every shortcut of [appKey]'s app and profile kept here, on home or chosen
     * as an action. Telling it home's alone would unpin the chosen ones, and one the app has
     * since dropped could never be pinned again, so while the chosen ones are not read yet (or
     * cannot be) the app waits until they are. It waits too while this launcher is not the home
     * app, when the system would not listen. Main thread only.
     */
    fun keepShortcutsPinned(appKey: String) = waitingToPin.keep(appKey)

    /** Tells the system about every app still waiting, once it can be told; see [keepShortcutsPinned]. Main thread only. */
    fun pinWaiting() = waitingToPin.flush()

    private fun canPin(): Boolean {
        val store = automation.appShortcuts.store
        return store.items.value != null && !store.unreadable.value && shortcuts.available
    }

    private fun tellPinned(appKey: String): Boolean {
        val chosen = automation.appShortcuts.store.items.value.orEmpty().map { it.appKey to it.shortcutId }
        return shortcuts.keepPinned(appKey, AppChoices.keptShortcuts(appKey, prefs.pins.filterIsInstance<Pin.Shortcut>(), chosen + mailShortcuts()))
    }

    // The account shortcuts the email page took from K-9's and Thunderbird's lists, as app keys of
    // the owner's own profile, where the page lists them, to the account's shortcut id.
    private fun mailShortcuts(): List<Pair<String, String>> {
        val own = getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())
        return mail.accounts.value.mapNotNull { account ->
            account.accountId?.takeIf { account.app.opensAccount == MailApp.Opening.ByAccountId }?.let { "${account.pkg}/#$own" to it }
        }
    }

    // Whose a cover's saved copy is: the identity of the saved account whose source gives it, ""
    // for a cover no account's (the phone's, a catalogue's public pictures), null while not known.
    private fun coverOwner(artwork: String): String? {
        val source = LateAddress.artSourceOf(artwork) ?: return ""
        return if (sources.accounts.value.any { it.id == source }) sources.identityOf(source)?.fileKey else ""
    }

    // Who a rating of the source named [source] is sent as: the saved account it belongs to, or
    // the YouTube Music account signed in; null for a source with no outbox (the phone's own music).
    private fun ratingIdentity(source: String): Identity? =
        if (source == YtMusicSource.NAME) {
            (ytMusicAccount.state.value as? YtMusicAccount.State.SignedIn)?.let { Identity(YT_MUSIC_SERVER, it.name, YtMusicSource.NAME) }
        } else {
            sources.identityOf(source)
        }

    // Ratings waiting go only as the account they were set under: once the servers are built,
    // every outbox whose account is gone, or now someone else, is let go, and the same for the
    // YouTube Music account as it signs in and out.
    private fun keepRatingOutboxes(outboxes: Outboxes<Rating>) {
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        io.launch {
            sources.ready.first { it }
            sources.identities.collect { ids ->
                outboxes.keepOnly(ids) { it.account != YtMusicSource.NAME }
                // Those just read go out now if they can, rather than at the next offer.
                ratingSaver.sendWaiting()
            }
        }
        io.launch {
            ytMusicAccount.state.collect { state ->
                if (state is YtMusicAccount.State.Opening) return@collect
                val signed = (state as? YtMusicAccount.State.SignedIn)?.let { Identity(YT_MUSIC_SERVER, it.name, YtMusicSource.NAME) }
                outboxes.keepOnly(setOfNotNull(signed)) { it.account == YtMusicSource.NAME }
            }
        }
    }

    // Saved covers are named by the source's id and the item's, not by who the account is: when
    // an identity goes (signed out, or signed in again as someone else) every saved cover goes,
    // so none is ever shown for another server or user. A cover still on its way is not saved.
    private fun forgetCoversOfGoneIdentities(saved: SavedAnswers) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var before = emptySet<Identity>()
            sources.identities.collect { now ->
                if ((before - now).isNotEmpty()) saved.clear()
                before = now
            }
        }
    }

    private companion object {
        /** The name every listen sent to ListenBrainz carries as its player. */
        const val PLAYER_NAME = "gemstone"

        /** How often what waited is offered again while the phone stays online. */
        const val SEND_WAITING_EVERY_MS = 3 * 60 * 1000L

        /** How much room the saved covers take at most. */
        const val COVERS_LIMIT_BYTES = 64L shl 20

        /** Where a YouTube Music account's ratings are sent, as its identity names it. */
        const val YT_MUSIC_SERVER = "music.youtube.com"
    }

    // The catalogue's updates are worked out again whenever its copy or the apps on the phone
    // change; only this profile's apps with an icon to launch count, as installs from here go to
    // this profile and the launcher's list holds only apps it can launch.
    private fun watchUpdates() {
        val me = Process.myUserHandle()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            combine(apps.apps, fdroid.revision) { list, _ -> list.filter { it.user == me }.mapTo(HashSet()) { it.component.packageName } }
                .collectLatest { fdroid.checkUpdates(it) }
        }
    }

    // Its catalogue is kept outside backups, as it can always be read again, and downloads go to
    // the cache. Downloads get longer than a server call's twenty seconds: the catalogue is large.
    // They stay on https: a redirect to plain http is not followed.
    private fun fdroidMarket(http: OkHttpClient): FdroidMarket {
        val downloads = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
        val store = CatalogueStore(File(noBackupFilesDir, "fdroid"))
        val locales = LocaleList.getDefault().let { list -> (0 until list.size()).map { list[it].toLanguageTag() } }
        val parser = IndexParser(Device(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toList(), locales))
        return FdroidMarket(
            store,
            CatalogueFetcher(downloads, File(cacheDir, "fdroid"), store, parser),
            PhoneApps(packageManager),
            ApkInstaller(this, downloads).also { apkInstaller = it },
            { onUnmeteredNetwork(this) },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }
}
