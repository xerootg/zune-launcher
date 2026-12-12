package io.github.xerootg.gemstone

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import io.github.xerootg.gemstone.email.EmailScreen
import io.github.xerootg.gemstone.email.MailAccountFormScreen
import io.github.xerootg.gemstone.apps.AppsScreen
import io.github.xerootg.gemstone.apps.ConversationsScreen
import io.github.xerootg.gemstone.apps.RenameAppScreen
import io.github.xerootg.gemstone.automation.AutomationScreen
import io.github.xerootg.gemstone.automation.HaChooseScreen
import io.github.xerootg.gemstone.automation.WebHookFormScreen
import io.github.xerootg.gemstone.automation.CommandFormScreen
import io.github.xerootg.gemstone.automation.ShortcutPickerScreen
import io.github.xerootg.gemstone.calendar.CalendarScreen
import io.github.xerootg.gemstone.chats.ChatLinkFormScreen
import io.github.xerootg.gemstone.chats.Shared
import io.github.xerootg.gemstone.chats.sharedLinkForm
import io.github.xerootg.gemstone.automation.commands.PickedShortcut
import io.github.xerootg.gemstone.contacts.ContactDetailScreen
import io.github.xerootg.gemstone.contacts.ContactsScreen
import io.github.xerootg.gemstone.data.Contact
import io.github.xerootg.gemstone.data.SettingValues
import io.github.xerootg.gemstone.earbuds.FrontObserver
import io.github.xerootg.gemstone.home.HomeScreen
import io.github.xerootg.gemstone.home.HomeState
import io.github.xerootg.gemstone.home.queuedKind
import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Book
import io.github.xerootg.gemstone.media.Episode
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.MarketAlbum
import io.github.xerootg.gemstone.media.MarketApp
import io.github.xerootg.gemstone.media.MarketAppList
import io.github.xerootg.gemstone.media.MarketSong
import io.github.xerootg.gemstone.media.Podcast
import io.github.xerootg.gemstone.media.Series
import io.github.xerootg.gemstone.media.Video
import io.github.xerootg.gemstone.market.MarketAlbumPage
import io.github.xerootg.gemstone.market.MarketAppCategoryPage
import io.github.xerootg.gemstone.market.MarketAppPage
import io.github.xerootg.gemstone.market.MarketAppsScreen
import io.github.xerootg.gemstone.market.LibraryShelf
import io.github.xerootg.gemstone.market.MarketLibraryScreen
import io.github.xerootg.gemstone.market.MarketMusicScreen
import io.github.xerootg.gemstone.market.MarketScreen
import io.github.xerootg.gemstone.market.MarketSearchScreen
import io.github.xerootg.gemstone.market.MarketSongPage
import io.github.xerootg.gemstone.updates.onUnmeteredNetwork
import io.github.xerootg.gemstone.market.TopAlbumsScreen
import io.github.xerootg.gemstone.market.TopSongsScreen
import io.github.xerootg.gemstone.messaging.AppPickerScreen
import io.github.xerootg.gemstone.messaging.ConversationScreen
import io.github.xerootg.gemstone.messaging.MessagingScreen
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.motion.GemOverscrollFactory
import io.github.xerootg.gemstone.motion.LocalBack
import io.github.xerootg.gemstone.motion.LocalFinish
import io.github.xerootg.gemstone.motion.LocalAnimationsRemoved
import io.github.xerootg.gemstone.motion.LocalTilt
import io.github.xerootg.gemstone.motion.gemCard
import io.github.xerootg.gemstone.music.AlbumPage
import io.github.xerootg.gemstone.music.ArtistPage
import io.github.xerootg.gemstone.music.GenrePage
import io.github.xerootg.gemstone.music.LocalArtwork
import io.github.xerootg.gemstone.music.MusicScreen
import io.github.xerootg.gemstone.music.NowPlayingListScreen
import io.github.xerootg.gemstone.music.NowPlayingScreen
import io.github.xerootg.gemstone.motion.GemNavHost
import io.github.xerootg.gemstone.motion.GemNavigator
import io.github.xerootg.gemstone.pictures.PictureFolderScreen
import io.github.xerootg.gemstone.pictures.PictureViewer
import io.github.xerootg.gemstone.pictures.PicturesScreen
import io.github.xerootg.gemstone.podcasts.BookPage
import io.github.xerootg.gemstone.podcasts.EpisodePage
import io.github.xerootg.gemstone.navigation.NavigationAppAddScreen
import io.github.xerootg.gemstone.navigation.NavigationAppsScreen
import io.github.xerootg.gemstone.navigation.NavigationScreen
import io.github.xerootg.gemstone.navigation.PlaceScreen
import io.github.xerootg.gemstone.podcasts.FeedsScreen
import io.github.xerootg.gemstone.podcasts.PodcastPage
import io.github.xerootg.gemstone.podcasts.PodcastsScreen
import io.github.xerootg.gemstone.settings.AccountScreen
import io.github.xerootg.gemstone.settings.ContactsTap
import io.github.xerootg.gemstone.settings.ScrobbleAccountScreen
import io.github.xerootg.gemstone.settings.VikunjaAccountScreen
import io.github.xerootg.gemstone.settings.VikunjaPasswordScreen
import io.github.xerootg.gemstone.settings.VikunjaSignInScreen
import io.github.xerootg.gemstone.todo.vikunja.OidcProvider
import io.github.xerootg.gemstone.todo.vikunja.Vikunja
import io.github.xerootg.gemstone.settings.ExportScreen
import io.github.xerootg.gemstone.settings.ImportScreen
import io.github.xerootg.gemstone.settings.KeepAccountScreen
import io.github.xerootg.gemstone.settings.KeepSignInScreen
import io.github.xerootg.gemstone.settings.NextcloudAccountScreen
import io.github.xerootg.gemstone.settings.SettingPage
import io.github.xerootg.gemstone.settings.SettingPageScreen
import io.github.xerootg.gemstone.settings.SettingsScreen
import io.github.xerootg.gemstone.settings.SourcesScreen
import io.github.xerootg.gemstone.settings.YtMusicSignInScreen
import io.github.xerootg.gemstone.settings.YtMusicWarningScreen
import io.github.xerootg.gemstone.settings.PermissionStanding
import io.github.xerootg.gemstone.settings.answersFor
import io.github.xerootg.gemstone.settings.contactsTap
import io.github.xerootg.gemstone.settings.permissionsTap
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.LocalGemFace
import io.github.xerootg.gemstone.ui.OverlayState
import io.github.xerootg.gemstone.ui.GemAccents
import io.github.xerootg.gemstone.ui.GemOverlays
import io.github.xerootg.gemstone.ui.resolveAccent
import io.github.xerootg.gemstone.ui.systemAccent
import io.github.xerootg.gemstone.ui.gemPalette
import io.github.xerootg.gemstone.ui.gemTypeDensity
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.videos.SeasonPage
import io.github.xerootg.gemstone.videos.ShowPage
import io.github.xerootg.gemstone.videos.VideoPage
import io.github.xerootg.gemstone.videos.VideoPlayerScreen
import io.github.xerootg.gemstone.videos.VideosScreen
import io.github.xerootg.gemstone.videos.YouTubeChannelPage
import kotlinx.coroutines.launch

sealed interface Screen {
    /**
     * A page the owner types into before anything is saved. Home is the only way back to a home
     * app, so a press of it that brings the launcher back from another app (where the owner went
     * to copy an address or a token, say) leaves a form in place, with what was typed, rather
     * than going back to the menu. A press while the launcher is in front still goes to the menu.
     * Each form opts in by being one; see [applyHomePress]. A form moves as a setting's page does.
     */
    sealed interface Form : Screen

    data object Home : Screen
    data object Apps : Screen

    /** The launcher's own name for the app with key [key]. */
    data class RenameApp(val key: String) : Form

    /** The conversations the app [appKey] offers. */
    data class AppConversations(val appKey: String) : Screen
    data object Contacts : Screen
    data class ContactDetail(val contact: Contact) : Screen
    data object Messaging : Screen
    data object MessagingApps : Screen

    /** The owner's mail accounts across their mail apps, and adding or renaming one ([MailAccountForm]). */
    data object Email : Screen
    data class MailAccountForm(val id: String?) : Form

    /** The phone's calendar: one day, the agenda ahead, and to-do. */
    data object Calendar : Screen

    /**
     * A conversation by its id, with who it is with as its notification named them and its app.
     * Both are kept for the header once it is gone, and [who] ties the page to that person.
     */
    data class Conversation(val id: String, val who: String, val owner: String) : Screen
    data object Settings : Screen

    /** One setting's own page. */
    data class Setting(val page: SettingPage) : Screen
    data object Sources : Screen

    /** What signing in to YouTube Music means, then the browser view to sign in with. */
    data object YtMusicWarning : Screen
    data object YtMusicSignIn : Form

    /** The Google Keep sign-in: what it means and how it stands, then the browser view to sign in with. */
    data object KeepAccount : Screen
    data object KeepSignIn : Form

    /** A server's sign-in, by account id and kind of server; a null id adds a new server. */
    data class Account(val id: String?, val kind: String) : Form

    /** The ListenBrainz token that plays are reported with. */
    data object ScrobbleAccount : Form

    /** The Vikunja account: the server and how to sign in, or who is signed in; then the provider's page, or a user name and password. */
    data object VikunjaAccount : Form
    data class VikunjaSignIn(val found: Vikunja.LookUp.Found, val provider: OidcProvider) : Form
    data class VikunjaPassword(val found: Vikunja.LookUp.Found) : Form

    /** The Nextcloud account: the server and signing in through the browser, or who is signed in. */
    data object NextcloudAccount : Form

    /** Exporting every setting to a file sealed with a passphrase, and importing one. */
    data object BackupExport : Form
    data object BackupImport : Form
    data object Music : Screen
    data class MusicArtist(val artist: Artist) : Screen
    data class MusicAlbum(val album: Album) : Screen
    data class MusicGenre(val genre: Genre) : Screen
    data object NowPlaying : Screen
    data object NowPlayingList : Screen
    data object Videos : Screen
    data class VideoShow(val show: Series) : Screen
    data class VideoSeason(val season: Series, val show: Series) : Screen

    /** A film's or an episode's page; an episode carries its [season], which plays on from it. */
    data class VideoDetail(val video: Video, val season: Series? = null) : Screen
    data class YouTubeChannel(val channel: io.github.xerootg.gemstone.sources.youtube.YouTubeChannel) : Screen
    data object VideoPlayer : Screen
    /** The pictures page, one album's or month's pictures, and the viewer over them from [start], its slideshow playing when [slideshow]. */
    data object Pictures : Screen
    data class PictureFolder(val folder: io.github.xerootg.gemstone.sources.immich.PictureFolder) : Screen
    data class PictureViewer(val folder: io.github.xerootg.gemstone.sources.immich.PictureFolder, val start: Int, val slideshow: Boolean) : Screen
    data object Podcasts : Screen
    data class PodcastShow(val podcast: Podcast) : Screen
    data class PodcastEpisode(val episode: Episode, val podcast: Podcast) : Screen
    data class Audiobook(val book: Book) : Screen

    /** The maps app and the saved places. */
    data object Navigation : Screen

    /** A saved place's form by id, or adding one when [id] is null with its name set to [suggested]. */
    data class PlaceForm(val id: String?, val suggested: String = "") : Form

    /** Choosing the navigation apps, and adding one that cannot be handed a place. */
    data object NavigationApps : Screen
    data object NavigationAppAdd : Screen

    /** Actions on other systems, opened at the action with id [focus] when one is given. */
    data class Automation(val focus: String? = null) : Screen

    /** Choosing which Home Assistant entities of [domain] the automation page shows. */
    data class AutomationChoose(val domain: String) : Screen

    /** A web hook's form by id, or adding one when [id] is null. */
    data class WebHookForm(val id: String?) : Form

    /**
     * The form of a command of the kind with provider id [kind], by id, or adding one when [id]
     * is null; a shortcut being added carries the one [pick]ed for it.
     */
    data class CommandForm(val kind: String, val id: String?, val pick: PickedShortcut? = null) : Form

    /**
     * A conversation link's form by id, or adding one when [id] is null: starting from a link
     * [shared] from another app ([sharedText] when what was shared held none), opened from the
     * chat app installed as [pkg] when it was opened from one.
     */
    data class ChatLinkForm(val id: String?, val shared: String = "", val sharedText: Boolean = false, val pkg: String? = null) : Form

    /** Every shortcut the apps offer, to pick one to add to the automation page. */
    data object ShortcutPicker : Screen

    /** The podcasts subscribed to by feed address, and subscribing to more. */
    data object Feeds : Form

    /** The marketplace's front page, its music section and its two charts. */
    data object Marketplace : Screen
    data object MarketMusic : Screen
    data object MarketTopAlbums : Screen
    data object MarketTopSongs : Screen

    /** An album or a song from the catalogue with id [provider]. */
    data class MarketAlbumPage(val provider: String, val album: MarketAlbum) : Screen
    data class MarketSongPage(val provider: String, val song: MarketSong) : Screen

    /** One shelf of the owner's library at the catalogues signed in to. */
    data class MarketLibrary(val shelf: LibraryShelf) : Screen

    /** What the catalogues found for [query]. */
    data class MarketSearch(val query: String) : Screen

    /** The apps section, one category of the catalogue with id [provider], and one app from it. */
    data object MarketApps : Screen
    data class MarketAppCategory(val provider: String, val list: MarketAppList) : Screen
    data class MarketAppPage(val provider: String, val app: MarketApp) : Screen
}

/**
 * Opens a screen from parts shown on many screens, such as an app row's menu, which have no
 * navigation of their own handed to them.
 */
val LocalOpen = staticCompositionLocalOf<(Screen) -> Unit> { {} }

/** The longest the first frame waits for the owner's fonts. */
private const val MAX_FIRST_FRAME_WAIT_MS = 500L

class MainActivity : ComponentActivity() {
    private val app get() = application as GemApp
    // A new object for each press, so the root acts on every one, even two alike.
    private val homePress = mutableStateOf<HomeKeyPress?>(null)

    // Text another app shared to pin a conversation from; the root opens the form with it once.
    private val sharedLink = mutableStateOf<Shared?>(null)

    // From resumed until stopped: a home press in that time came while the launcher was in front.
    // A pause alone (the shade pulled down, a dialog over it) still leaves it in front.
    private var inFront = false

    // Each answer is kept, and whether it counts as a refusal; see refusedOnce.
    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        markAnswer(Manifest.permission.READ_CONTACTS, granted)
        app.contacts.refresh()
    }

    private val calendarPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        markAnswer(Manifest.permission.READ_CALENDAR, granted)
        app.calendar.refresh()
    }

    private val musicPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        markAnswer(app.localMedia.audioPermission, granted)
        app.localMedia.refresh()
    }

    // Forced: picking a different few videos changes what can be read but not the permissions.
    // Sharing only some videos is an answer too, not a refusal.
    private val videoPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        markAnswer(app.localMedia.videoPermissions.first(), answers.values.any { it })
        app.localMedia.refresh(force = true)
    }

    private val earbudsPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        // Every permission the earbuds need is kept, so a later tap can tell any one refused for good.
        answersFor(app.earbuds.permissions, answers, ::grantedNow).forEach { (permission, granted) -> markAnswer(permission, granted) }
        app.earbuds.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The earbuds scan follows the page being on show, which is from started, not resumed.
        lifecycle.addObserver(FrontObserver(app.earbuds::setInFront))
        // Started from the share sheet: a restart for the same share does not open it again.
        if (savedInstanceState == null) takeShared(intent)
        if (app.prefs.ownFonts) {
            // Read off the main thread from now, while the window comes up; the first frame
            // waits for them rather than flashing the bundled typeface and then swapping it.
            lifecycleScope.launch { app.ownFonts.load() }
            holdFirstFrameUntil { app.ownFonts.ready }
        }
        setContent {
            GemRoot(
                app = app,
                homeKey = homePress.value,
                shared = sharedLink.value,
                requestContacts = ::requestContacts,
                requestCalendar = ::requestCalendar,
                requestMusic = ::requestMusic,
                requestVideo = ::requestVideo,
                requestEarbuds = ::requestEarbuds,
                expandNotifications = ::expandNotifications,
                applyBars = ::applyBars,
            )
        }
    }

    /**
     * Holds back drawing the window until [ready], or [MAX_FIRST_FRAME_WAIT_MS] at the most, so a
     * slow phone shows the bundled typeface rather than nothing. Declining a draw schedules the
     * next frame, which asks again.
     */
    private fun holdFirstFrameUntil(ready: () -> Boolean) {
        val content = findViewById<View>(android.R.id.content)
        val start = SystemClock.uptimeMillis()
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!ready() && SystemClock.uptimeMillis() - start < MAX_FIRST_FRAME_WAIT_MS) return false
                content.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Coming back from another app, home arrives here before onResume, so [inFront] is still false.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) homePress.value = HomeKeyPress(wasInFront = inFront)
        takeShared(intent)
    }

    // Text shared to "pin this conversation" opens the form; see [sharedLinkForm].
    private fun takeShared(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND) sharedLink.value = Shared(sharedLinkForm(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)))
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        app.contacts.refresh()
        app.calendar.refresh()
        app.localMedia.refresh()
        app.sources.refresh()
        app.tilt.resume(ContextCompat.getDisplayOrDefault(this))
        app.offline.startIfPending()
        app.launcherUpdates.checkIfDue(onUnmeteredNetwork(this))
        // Becoming the home app again happens elsewhere, so pins that could not be told are told here.
        app.pinWaiting()
    }

    // Leaving the front and the screen going off both pause, so the sensor stops for both. The
    // launcher can still be on show while paused, so a swing under way settles rather than jumps.
    override fun onPause() {
        app.tilt.pause()
        super.onPause()
    }

    // Stopped, nothing is drawn, so no swing is left running.
    override fun onStop() {
        inFront = false
        app.tilt.stop()
        super.onStop()
    }

    private fun markAnswer(permission: String, granted: Boolean) {
        app.prefs.noteAnswer(permission, granted, shouldShowRequestPermissionRationale(permission))
    }

    // Asked from contacts and from the settings list. Once allowed, or refused for good, the
    // switch is on this app's page in system settings.
    private fun requestContacts() {
        val permission = Manifest.permission.READ_CONTACTS
        val tap = contactsTap(
            granted = app.contacts.granted.value,
            refused = app.prefs.hasRefused(permission),
            rationale = shouldShowRequestPermissionRationale(permission),
        )
        when (tap) {
            ContactsTap.AppSettings -> openAppSettings()
            ContactsTap.Ask -> contactsPermission.launch(permission)
        }
    }

    // Asked from the calendar page. Refused for good, the switch is on this app's page in system settings.
    private fun requestCalendar() {
        val permission = Manifest.permission.READ_CALENDAR
        if (app.prefs.hasRefused(permission) && !shouldShowRequestPermissionRationale(permission)) {
            openAppSettings()
        } else {
            calendarPermission.launch(permission)
        }
    }

    // Music asks for audio only; video is a separate question for the video screens.
    private fun requestMusic() {
        val permission = app.localMedia.audioPermission
        if (app.prefs.hasRefused(permission) && !shouldShowRequestPermissionRationale(permission)) {
            // Refused for good: the system no longer shows the question, so asking would do
            // nothing. The switch is on this app's page in system settings.
            openAppSettings()
        } else {
            musicPermission.launch(permission)
        }
    }

    // Video asks for itself, and on Android 14 and later also offers sharing only some videos.
    private fun requestVideo() {
        val permissions = app.localMedia.videoPermissions
        val main = permissions.first()
        // With only some videos shared the system always shows its question again, to pick others.
        val limited = app.localMedia.access.value.videoLimited
        if (!limited && app.prefs.hasRefused(main) && !shouldShowRequestPermissionRationale(main)) {
            openAppSettings()
        } else {
            videoPermission.launch(permissions.toTypedArray())
        }
    }

    // Asked only from the earbuds page. With any of its permissions refused for good, as with
    // music, the switches are on this app's page in system settings.
    private fun requestEarbuds() {
        val permissions = app.earbuds.permissions
        val standings = permissions.map {
            PermissionStanding(grantedNow(it), app.prefs.hasRefused(it), shouldShowRequestPermissionRationale(it))
        }
        when (permissionsTap(standings)) {
            ContactsTap.AppSettings -> openAppSettings()
            ContactsTap.Ask -> earbudsPermissions.launch(permissions.toTypedArray())
        }
    }

    private fun grantedNow(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: ActivityNotFoundException) {
            Log.w("MainActivity", "no settings page for this app", e)
        }
    }

    private fun applyBars(dark: Boolean, background: Int) {
        window.setBackgroundDrawable(ColorDrawable(background))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    // There is no public API for a launcher to open the shade; this is the long-standing hidden one.
    @SuppressLint("WrongConstant", "PrivateApi")
    private fun expandNotifications() {
        try {
            val service = getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(service)
        } catch (e: Exception) {
            Log.w("MainActivity", "cannot expand notifications", e)
        }
    }
}

@Composable
private fun GemRoot(
    app: GemApp,
    homeKey: HomeKeyPress?,
    shared: Shared?,
    requestContacts: () -> Unit,
    requestCalendar: () -> Unit,
    requestMusic: () -> Unit,
    requestVideo: () -> Unit,
    requestEarbuds: () -> Unit,
    expandNotifications: () -> Unit,
    applyBars: (Boolean, Int) -> Unit,
) {
    val prefs = app.prefs
    val dark = when (prefs.theme) {
        SettingValues.THEME_DARK -> true
        SettingValues.THEME_LIGHT -> false
        else -> isSystemInDarkTheme()
    }
    // Read again when the configuration changes, as it does when the wallpaper's colours do.
    val context = LocalContext.current
    val system = remember(LocalConfiguration.current) { systemAccent(context) }
    val fixedAccents = remember { GemAccents.map { it.second } }
    // The menu panel is in the text colour, so its accent takes the tone for the other background.
    val palette = gemPalette(
        dark,
        resolveAccent(prefs.accent, fixedAccents, system, dark),
        resolveAccent(prefs.accent, fixedAccents, system, !dark),
    )
    SideEffect { applyBars(dark, palette.background.toArgb()) }
    val face = app.ownFonts.faceFor(prefs.ownFonts)
    LaunchedEffect(prefs.tilt) { app.tilt.wanted = prefs.tilt }
    // Chosen while the launcher runs, the owner's fonts are read then; a second read returns at once.
    LaunchedEffect(prefs.ownFonts) { if (prefs.ownFonts) app.ownFonts.load() }

    val scope = rememberCoroutineScope()
    val navigator = remember { GemNavigator<Screen>(scope, Screen.Home) { it.motion } }
    // Straight after an import's restart, the backup page says how it went.
    LaunchedEffect(Unit) { if (app.showImported()) navigator.push(Screen.Setting(SettingPage.Backup)) }
    val open: (Screen, HeroOrigin?) -> Unit = { target, hero -> navigator.push(target, hero) }
    // Kept the same from frame to frame, so providing it never redraws the screens.
    val openPlain = remember<(Screen) -> Unit> { { navigator.push(it) } }
    val overlay = remember { OverlayState() }
    val home = remember { HomeState() }

    LaunchedEffect(homeKey) {
        val press = homeKey ?: return@LaunchedEffect
        applyHomePress(press, navigator, overlay, home, queuedKind(app.playback.current.value, app.playback.queue.value), scope)
    }

    // A menu left open is closed first, so it never covers the form the share opens.
    LaunchedEffect(shared) { shared?.let { overlay.close(); navigator.push(it.form) } }

    // An open overlay hears back first: see [GemOverlays].
    BackHandler {
        if (!navigator.pop()) scope.launch { home.close() }
    }

    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalGemFace provides face,
        LocalOverlay provides overlay,
        LocalBack provides { navigator.pop() },
        LocalFinish provides { navigator.finish() },
        LocalOpen provides openPlain,
        LocalArtwork provides app.artwork,
        LocalTilt provides app.tilt.state,
        LocalAnimationsRemoved provides app.tilt.animationsRemoved,
        // Every list, grid and pager slides past its ends as one sheet rather than stretching.
        LocalOverscrollFactory provides GemOverscrollFactory(),
        // Type follows the canvas unit, not the system's font-size setting.
        LocalDensity provides gemTypeDensity(gemUnits(1f)),
    ) {
        // The background stays square to the viewer; every screen and the menu over them turn
        // together as one card, the video player's included until a swing it starts on settles.
        Box(Modifier.fillMaxSize().background(palette.background)) {
            Box(Modifier.fillMaxSize().gemCard()) {
                // While a menu, picker or question is open a screen reader cannot reach the screen
                // under it, so a question cannot be passed by double-tapping a row behind it.
                GemNavHost(navigator, if (overlay.isOpen) Modifier.clearAndSetSemantics {} else Modifier) { screen ->
                    when (screen) {
                        Screen.Home -> HomeScreen(
                            app = app,
                            state = home,
                            onOpen = { target, hero -> navigator.push(target, hero) },
                            onOpenContact = { navigator.push(Screen.ContactDetail(it)) },
                            onOpenNowPlaying = { navigator.push(Screen.NowPlaying) },
                            onOpenEarbuds = { navigator.push(Screen.Setting(SettingPage.Earbuds)) },
                            expandNotifications = expandNotifications,
                            requestContacts = requestContacts,
                        )
                        Screen.Apps -> AppsScreen(app)
                        is Screen.RenameApp -> RenameAppScreen(app, screen.key)
                        is Screen.AppConversations -> ConversationsScreen(app, screen.appKey)
                        Screen.Contacts -> ContactsScreen(
                            app = app,
                            requestAccess = requestContacts,
                            onOpen = { navigator.push(Screen.ContactDetail(it)) },
                        )
                        is Screen.ContactDetail -> ContactDetailScreen(app, screen.contact)
                        Screen.Messaging -> MessagingScreen(app, open)
                        Screen.MessagingApps -> AppPickerScreen(app)
                        Screen.Email -> EmailScreen(app, openPlain)
                        is Screen.MailAccountForm -> MailAccountFormScreen(app, screen.id)
                        Screen.Calendar -> CalendarScreen(app, requestCalendar) { navigator.push(Screen.KeepAccount) }
                        is Screen.Conversation -> ConversationScreen(app, screen)
                        Screen.Settings -> SettingsScreen(app, requestContacts, open)
                        is Screen.Setting -> SettingPageScreen(app, screen.page, requestEarbuds, open)
                        Screen.YtMusicWarning -> YtMusicWarningScreen(app, open)
                        // Done, it returns past the warning to the settings page it began on.
                        // Only from the top: a sign-in finishing as the owner backs out must not pop twice more.
                        // A sign-in that succeeded changes the page beneath, so the header goes back to its own place.
                        Screen.YtMusicSignIn -> YtMusicSignInScreen(app) { if (navigator.top.screen == Screen.YtMusicSignIn) navigator.finish(2) }
                        Screen.KeepAccount -> KeepAccountScreen(app, open)
                        // Done, it returns to the Google Keep page, only from the top as above.
                        Screen.KeepSignIn -> KeepSignInScreen(app) { if (navigator.top.screen == Screen.KeepSignIn) navigator.finish() }
                        is Screen.MarketLibrary -> MarketLibraryScreen(app, screen.shelf, open)
                        Screen.Sources -> SourcesScreen(app, requestMusic, open)
                        is Screen.Account -> AccountScreen(app, screen.id, screen.kind)
                        Screen.ScrobbleAccount -> ScrobbleAccountScreen(app)
                        Screen.VikunjaAccount -> VikunjaAccountScreen(app, open)
                        // Done, each returns to Vikunja's page, only from the top: one finishing as the owner backs out must not pop again.
                        is Screen.VikunjaSignIn -> VikunjaSignInScreen(app, screen.found, screen.provider) { if (navigator.top.screen == screen) navigator.finish() }
                        is Screen.VikunjaPassword -> VikunjaPasswordScreen(app, screen.found) { if (navigator.top.screen == screen) navigator.finish() }
                        Screen.NextcloudAccount -> NextcloudAccountScreen(app)
                        Screen.BackupExport -> ExportScreen(app)
                        Screen.BackupImport -> ImportScreen(app)
                        Screen.Music -> MusicScreen(app, requestMusic, open)
                        is Screen.MusicArtist -> ArtistPage(app, screen.artist, open)
                        is Screen.MusicAlbum -> AlbumPage(app, screen.album, open)
                        is Screen.MusicGenre -> GenrePage(app, screen.genre, open)
                        Screen.NowPlaying -> NowPlayingScreen(app, open)
                        Screen.NowPlayingList -> NowPlayingListScreen(app)
                        Screen.Videos -> VideosScreen(app, requestVideo, open)
                        is Screen.VideoShow -> ShowPage(app, screen.show, open)
                        is Screen.VideoSeason -> SeasonPage(app, screen.season, screen.show, open)
                        is Screen.VideoDetail -> VideoPage(app, screen.video, screen.season, open)
                        is Screen.YouTubeChannel -> YouTubeChannelPage(app, screen.channel, open)
                        Screen.VideoPlayer -> VideoPlayerScreen(app)
                        Screen.Pictures -> PicturesScreen(app, open)
                        is Screen.PictureFolder -> PictureFolderScreen(app, screen.folder, open)
                        is Screen.PictureViewer -> PictureViewer(app, screen.folder, screen.start, screen.slideshow, open)
                        Screen.Podcasts -> PodcastsScreen(app, open)
                        is Screen.PodcastShow -> PodcastPage(app, screen.podcast, open)
                        is Screen.PodcastEpisode -> EpisodePage(app, screen.episode, screen.podcast, open)
                        is Screen.Audiobook -> BookPage(app, screen.book, open)
                        Screen.Feeds -> FeedsScreen(app) { navigator.push(it) }
                        Screen.Navigation -> NavigationScreen(app) { navigator.push(it) }
                        is Screen.PlaceForm -> PlaceScreen(app, screen.id, screen.suggested)
                        Screen.NavigationApps -> NavigationAppsScreen(app) { navigator.push(it) }
                        Screen.NavigationAppAdd -> NavigationAppAddScreen(app)
                        is Screen.Automation -> AutomationScreen(app, screen.focus) { navigator.push(it) }
                        is Screen.AutomationChoose -> HaChooseScreen(app, screen.domain)
                        is Screen.WebHookForm -> WebHookFormScreen(app, screen.id)
                        // Saving a picked shortcut goes back past the picker too, to where adding began.
                        is Screen.CommandForm -> CommandFormScreen(app, screen.kind, screen.id, screen.pick) {
                            if (navigator.top.screen == screen) navigator.finish(if (screen.pick != null) 2 else 1)
                        }
                        Screen.ShortcutPicker -> ShortcutPickerScreen(app) { navigator.push(it) }
                        is Screen.ChatLinkForm -> ChatLinkFormScreen(app, screen.id, screen.shared, screen.sharedText, screen.pkg) {
                            if (navigator.top.screen == screen) navigator.finish()
                        }
                        Screen.Marketplace -> MarketScreen(app, open)
                        Screen.MarketMusic -> MarketMusicScreen(app, open)
                        Screen.MarketTopAlbums -> TopAlbumsScreen(app, open)
                        Screen.MarketTopSongs -> TopSongsScreen(app, open)
                        is Screen.MarketAlbumPage -> MarketAlbumPage(app, screen.provider, screen.album, open)
                        is Screen.MarketSongPage -> MarketSongPage(app, screen.provider, screen.song, open)
                        is Screen.MarketSearch -> MarketSearchScreen(app, screen.query, open)
                        Screen.MarketApps -> MarketAppsScreen(app, open)
                        is Screen.MarketAppCategory -> MarketAppCategoryPage(app, screen.provider, screen.list, open)
                        is Screen.MarketAppPage -> MarketAppPage(app, screen.provider, screen.app, open)
                    }
                }
                GemOverlays(overlay)
            }
        }
    }
}
