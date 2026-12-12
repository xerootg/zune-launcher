package io.github.xerootg.gemstone.settings

import io.github.xerootg.gemstone.ui.Question
import io.github.xerootg.gemstone.ui.LocalOverlay
import android.annotation.SuppressLint
import android.view.ContextThemeWrapper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.motion.LocalTransition
import io.github.xerootg.gemstone.sources.ytmusic.YtMusicAccount
import io.github.xerootg.gemstone.sources.ytmusic.YtSignInPages
import io.github.xerootg.gemstone.sources.ytmusic.browserMayHoldData
import io.github.xerootg.gemstone.sources.ytmusic.clearBrowserData
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.waiting
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What turning on YouTube Music or YouTube videos means, in plain sentences. */
private const val YtHint = "youtube music and youtube videos use the service's unofficial web interfaces, so they can stop working " +
    "whenever the service changes. using them this way is outside the service's terms of service."

private const val YtMusicDetail = "youtube music: in the marketplace, for mixes, and asked about each artist whose page you open and the song on now playing."

private const val YtVideosDetail = "youtube videos: subscriptions, channels and search in videos; tapping a video opens it in youtube."

/** What signing in means, said before the browser view opens. */
private const val SignInWarning = "this is not an official sign-in. it keeps a session for your google account on this phone, " +
    "sealed with a key that never leaves it. using it is outside the service's terms, and carries some risk of the account " +
    "being restricted. you can sign out at any time, which deletes the session from this phone."

private const val SwitchOnFirst = "switch youtube music or youtube videos on first."

private const val SignOutDeletes = "signing out deletes the session from this phone."
private const val SwitchOffSignsOut = "switching both off also signs you out, deleting the session from this phone."

internal const val NoWebView = "this phone's web view cannot be used right now: update or enable android system webview, then try again."

/**
 * The YouTube settings page: what it is, separate on/off switches for YouTube Music and YouTube
 * videos, and one shared optional sign-in under them. Switching the last active one off while
 * signed in asks first, since having both off also signs out. Signed in, the page names the
 * account and offers sign out, which asks first too, and once after signing in asks whether to
 * send the ratings the phone holds of YouTube Music's songs to the account.
 */
@Composable
internal fun YtMusicSettings(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val prefs = app.prefs
    val account = app.ytMusicAccount
    val musicOn by prefs.ytMusic.collectAsState()
    val videosOn by prefs.ytVideos.collectAsState()
    val anyOn = musicOn || videosOn
    val state by account.state.collectAsState()
    // While the sealed session is still being opened it may be there, so turning both off asks first then too.
    val mayBeSignedIn = state !is YtMusicAccount.State.SignedOut
    val overlay = LocalOverlay.current
    // Switching off the only one on while the account may be signed in signs out too, so it asks first.
    fun switchOff(which: String, last: Boolean, off: () -> Unit) {
        if (last && mayBeSignedIn) {
            overlay.ask(Question("switch youtube $which off?", "switch off and sign out", SwitchOffSignsOut) {
                account.signOut()
                off()
            })
        } else {
            off()
        }
    }
    Explain(YtHint)
    Spacer(Modifier.height(gemUnits(8f)))
    Explain(YtMusicDetail)
    ChoiceGroup {
        SettingRow("on", selected = musicOn, spoken = "youtube music, on") { prefs.chooseYtMusic(true) }
        SettingRow("off", selected = !musicOn, spoken = "youtube music, off") {
            switchOff("music", last = musicOn && !videosOn) { prefs.chooseYtMusic(false) }
        }
    }
    Spacer(Modifier.height(gemUnits(12f)))
    Explain(YtVideosDetail)
    ChoiceGroup {
        SettingRow("on", selected = videosOn, spoken = "youtube videos, on") { prefs.chooseYtVideos(true) }
        SettingRow("off", selected = !videosOn, spoken = "youtube videos, off") {
            switchOff("videos", last = videosOn && !musicOn) { prefs.chooseYtVideos(false) }
        }
    }
    Spacer(Modifier.height(gemUnits(16f)))
    when (val now = state) {
        YtMusicAccount.State.Opening -> Unit
        is YtMusicAccount.State.SignedIn -> {
            val scopeNote = when {
                musicOn && videosOn -> "used for youtube music ratings, library and picks, and youtube video subscriptions and channels."
                videosOn -> "used for your youtube subscriptions and channels in videos."
                else -> "likes and dislikes go to your account, and your library and picks show in the marketplace."
            }
            Explain("signed in as ${now.name}. $scopeNote")
            SettingRow("sign out") { overlay.ask(Question("sign out of youtube?", "sign out", SignOutDeletes) { account.signOut() }) }
            if (musicOn) RatingOffer(account)
        }
        is YtMusicAccount.State.SignedOut -> {
            now.line?.let { Explain(it, Modifier.announced()) }
            SettingLink("sign in", blocked = if (anyOn) null else SwitchOnFirst) { open(Screen.YtMusicWarning, it) }
        }
    }
}

/** The once-only question about the phone's ratings, and how sending them went. */
@Composable
private fun RatingOffer(account: YtMusicAccount) {
    val offer by account.offer.collectAsState()
    val sent by account.offerLine.collectAsState()
    offer?.let { waiting ->
        if (waiting.sending) return@let Explain(waiting("sending your ratings…"), Modifier.announced())
        val count = if (waiting.count == 1) "1 rating" else "${waiting.count} ratings"
        Explain("this phone holds $count of youtube music songs. send them to your account?")
        SettingRow("yes, send them") { account.answer(YtMusicAccount.OfferAnswer.Yes) }
        SettingRow("no, keep them on this phone") { account.answer(YtMusicAccount.OfferAnswer.No) }
        SettingRow("not now") { account.answer(YtMusicAccount.OfferAnswer.NotNow) }
    }
    sent?.let { Explain(it, Modifier.announced()) }
}

// A line that appears on its own, read out by a screen reader when it does.
internal fun Modifier.announced() = semantics { liveRegion = LiveRegionMode.Polite }

/** What signing in means, in a few sentences; only "continue" goes on to the browser view. */
@Composable
fun YtMusicWarningScreen(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val musicOn by app.prefs.ytMusic.collectAsState()
    val videosOn by app.prefs.ytVideos.collectAsState()
    SettingPageFrame("sign in") {
        Explain(SignInWarning)
        Spacer(Modifier.height(gemUnits(16f)))
        SettingLink("continue", title = "sign in", blocked = if (musicOn || videosOn) null else SwitchOnFirst) { open(Screen.YtMusicSignIn, it) }
    }
}

/**
 * The browser view, on Google's own sign-in pages. The launcher never sees the password: it does
 * not inject anything into the pages, read their fields or change them. Once the sign-in lands on
 * the service's page, the session's cookies are taken, the view's data is wiped at once, and the
 * account proves and seals them; [done] then returns to settings. Leaving the page any way at all
 * wipes the view's data too, so backing out keeps nothing, and a mark set before the view is made
 * has the next start wipe it if the app stops before then. The view is paused while the launcher
 * is not in front.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YtMusicSignInScreen(app: GemApp, done: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val account = app.ytMusicAccount
    val scope = rememberCoroutineScope()
    var line by remember { mutableStateOf<String?>(null) }
    // Taken: the view is gone while the account checks the session, and after a failure until tried again.
    var taken by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var signing by remember { mutableStateOf<Job?>(null) }
    // Pages that follow the light or dark setting are told the launcher's own: the web view takes it
    // from its context's theme, and the app's window theme is always the dark one.
    val webTheme = if (LocalPalette.current.isDark) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar
    // The page stays drawn while it leaves; backing out stops a sign-in being checked at once, so
    // nothing is kept and it never returns as if it had finished.
    val leaving = LocalTransition.current.departing
    LaunchedEffect(leaving) { if (leaving) signing?.cancel() }
    DisposableEffect(Unit) { onDispose { clearBrowserData(context) } }
    LifecycleResumeEffect(web) {
        web?.onResume()
        onPauseOrDispose { web?.onPause() }
    }

    fun landed(view: WebView, url: String?) {
        if (taken) return
        var cookies: String? = null
        when (YtSignInPages.landing(url) { YtSignInPages.cookies().also { cookies = it } }) {
            YtSignInPages.Landing.NotYet -> Unit
            YtSignInPages.Landing.Session -> {
                taken = true
                view.stopLoading()
                clearBrowserData(context, viewAlive = true)
                checking = true
                signing = scope.launch {
                    val problem = account.signIn(cookies)
                    checking = false
                    if (problem == null) done() else line = problem
                }
            }
            YtSignInPages.Landing.NeedsUpdate -> line = YtMusicAccount.NEEDS_UPDATE
        }
    }

    GemScreen("sign in", contentTop = SettingsTop) {
        // The same lead as every other settings page, so the line sits where the warning's did.
        Spacer(Modifier.height(gemUnits(SettingsLead)))
        Explain(
            if (checking) waiting("signing in…") else line ?: "sign in to your google account on its own pages below.",
            Modifier.padding(bottom = gemUnits(8f)).announced(),
        )
        if (taken) {
            if (!checking) {
                SettingRow("try again") {
                    line = null
                    taken = false
                    attempt++
                }
            }
            return@GemScreen
        }
        key(attempt) {
            AndroidView(
                factory = { context ->
                    try {
                        browserMayHoldData(context.applicationContext)
                        WebView(ContextThemeWrapper(context, webTheme)).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            webViewClient = object : WebViewClient() {
                                // Web pages over https only: no app, no file, no plain address.
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                                    !YtSignInPages.mayOpen(request.url.toString())

                                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = landed(view, url)

                                override fun onPageFinished(view: WebView, url: String?) = landed(view, url)
                            }
                            // Only once the last attempt's cookies are gone.
                            val view = this
                            if (!clearBrowserData(context.applicationContext, viewAlive = true) { view.loadUrl(YtSignInPages.START) }) line = NoWebView
                        }.also { web = it }
                    } catch (e: RuntimeException) {
                        line = NoWebView
                        View(context)
                    }
                },
                onRelease = { view ->
                    if (web === view) web = null
                    (view as? WebView)?.destroy()
                },
                // The keyboard must not cover the page's fields and buttons: the window is edge to edge.
                modifier = Modifier.fillMaxSize().imePadding().navigationBarsPadding(),
            )
        }
    }
}
