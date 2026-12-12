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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.keep.KeepAccount
import io.github.xerootg.gemstone.keep.KeepSignInPages
import io.github.xerootg.gemstone.motion.LocalTransition
import io.github.xerootg.gemstone.sources.ytmusic.browserMayHoldData
import io.github.xerootg.gemstone.sources.ytmusic.clearBrowserData
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.waiting
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What signing in to Google Keep this way means, in plain sentences, with how to cut it off. */
private const val KeepWarning = "google keep offers no way in for other apps, so this uses an unofficial method that some " +
    "open-source tools use: you sign in on google's own page, and the launcher keeps a token that stands in for your google " +
    "account on this phone. that token can reach most of your google account, not only keep. it is kept only on this phone, " +
    "sealed with a key that never leaves it, and goes in a settings export sealed with your passphrase. google may stop this " +
    "working at any time. sign out removes the token from this phone. to cut it off from anywhere, open " +
    "myaccount.google.com/device-activity, find the android device that signed in on the day you signed in here, and sign " +
    "it out; changing your google password cuts it off too. if you back out of the sign-in after google's page has " +
    "finished, google may already have made that device entry, though nothing was kept here: sign it out the same way. " +
    "here your notes and checklists are only read, and checklist lines ticked or unticked: nothing is ever added, edited, " +
    "archived or deleted."

/** How the Google Keep sign-in stands, in one line. */
internal fun keepLine(state: KeepAccount.State): String? = when (state) {
    KeepAccount.State.Opening -> null
    is KeepAccount.State.SignedIn -> "signed in as ${state.email}; your lists show on the calendar page"
    is KeepAccount.State.SignedOut -> state.line ?: "not signed in; your long-term lists would show on the calendar page"
}

/** Google Keep's page: what signing in means, read before anything else, then sign in, or the account signed in and sign out. */
@Composable
fun KeepAccountScreen(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val account = app.keepAccount
    val state by account.state.collectAsState()
    val scope = rememberCoroutineScope()
    val overlay = LocalOverlay.current
    SettingPageFrame("google keep") {
        Explain(KeepWarning)
        Spacer(Modifier.height(gemUnits(16f)))
        when (val now = state) {
            KeepAccount.State.Opening -> Unit
            is KeepAccount.State.SignedIn -> {
                Explain("signed in as ${now.email}. your notes and checklists show under lists on the calendar page.")
                SettingRow("sign out") { overlay.ask(Question("sign out of google keep?", "sign out") { scope.launch { account.signOut() } }) }
            }
            is KeepAccount.State.SignedOut -> {
                now.line?.let { Explain(it, Modifier.announced()) }
                SettingLink("sign in") { open(Screen.KeepSignIn, it) }
            }
        }
    }
}

// How often the browser view's cookies are looked at, as Google's page may sit on its last step without loading anything more.
private const val TokenCheckMs = 1_000L

/**
 * The browser view, on Google's own page for adding an account to a phone. The launcher never sees
 * the password: it injects nothing into the page and reads none of its fields. Once the owner has
 * signed in and agreed, the one-time token the page leaves in a cookie is taken, the view's data is
 * wiped at once, and the account trades the token and seals what it gets; [done] then returns to
 * the Google Keep page. Leaving the page any way at all wipes the view's data too, so backing out
 * keeps nothing, and a mark set before the view is made has the next start wipe it if the app
 * stops before then. The view is paused while the launcher is not in front.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun KeepSignInScreen(app: GemApp, done: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val account = app.keepAccount
    val scope = rememberCoroutineScope()
    var line by remember { mutableStateOf<String?>(null) }
    // Taken: the view is gone while the account trades the token, and after a failure until tried again.
    var taken by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var web by remember { mutableStateOf<WebView?>(null) }
    // Set once the last attempt's cookies are gone and Google's page is loading, so a token is only ever taken from this attempt.
    var ready by remember { mutableStateOf(false) }
    var signing by remember { mutableStateOf<Job?>(null) }
    // The page is told the launcher's light or dark look through the view's theme.
    val webTheme = if (LocalPalette.current.isDark) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar
    // Backing out stops a sign-in being traded at once, so nothing is kept and it never returns as if it had finished.
    val leaving = LocalTransition.current.departing
    LaunchedEffect(leaving) { if (leaving) signing?.cancel() }
    // The page stays drawn while it slides away: a token arriving then is never traded. Read
    // through a state, as the view's callbacks and the check loop hold the first composition's look.
    val departing by rememberUpdatedState(leaving)
    DisposableEffect(Unit) { onDispose { clearBrowserData(context) } }
    LifecycleResumeEffect(web) {
        web?.onResume()
        onPauseOrDispose { web?.onPause() }
    }

    fun look(view: WebView) {
        if (taken || !ready || departing) return
        val token = KeepSignInPages.token() ?: return
        taken = true
        view.stopLoading()
        clearBrowserData(context, viewAlive = true)
        checking = true
        signing = scope.launch {
            val problem = account.signIn(token)
            checking = false
            if (problem == null) done() else line = problem
        }
    }

    // Looked at on every page and now and then between them, while the view is up.
    LaunchedEffect(web) {
        val view = web ?: return@LaunchedEffect
        while (!taken) {
            look(view)
            delay(TokenCheckMs)
        }
    }

    GemScreen("sign in", contentTop = SettingsTop) {
        Spacer(Modifier.height(gemUnits(SettingsLead)))
        Explain(
            if (checking) waiting("signing in…") else line ?: "sign in to your google account on its own page below, then agree.",
            Modifier.padding(bottom = gemUnits(8f)).announced(),
        )
        if (taken) {
            if (!checking) {
                SettingRow("try again") {
                    line = null
                    taken = false
                    ready = false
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
                                    !KeepSignInPages.mayOpen(request.url.toString())

                                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = look(view)

                                override fun onPageFinished(view: WebView, url: String?) = look(view)
                            }
                            // Only once the last attempt's cookies are gone.
                            val view = this
                            if (!clearBrowserData(context.applicationContext, viewAlive = true) {
                                    ready = true
                                    view.loadUrl(KeepSignInPages.START)
                                }) line = NoWebView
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
