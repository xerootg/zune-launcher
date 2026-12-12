package io.github.xerootg.gemstone.settings

import io.github.xerootg.gemstone.ui.Question
import io.github.xerootg.gemstone.ui.LocalOverlay
import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.motion.LocalTransition
import io.github.xerootg.gemstone.sources.ServerAddress
import io.github.xerootg.gemstone.sources.ytmusic.browserMayHoldData
import io.github.xerootg.gemstone.sources.ytmusic.clearBrowserData
import io.github.xerootg.gemstone.todo.vikunja.OidcProvider
import io.github.xerootg.gemstone.todo.vikunja.Vikunja
import io.github.xerootg.gemstone.todo.vikunja.VikunjaAccount
import io.github.xerootg.gemstone.todo.vikunja.VikunjaSignIn
import io.github.xerootg.gemstone.todo.vikunja.VikunjaTodo
import io.github.xerootg.gemstone.ui.EntryKind
import io.github.xerootg.gemstone.ui.GemIcon
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.GemTextBox
import io.github.xerootg.gemstone.ui.GemWideButton
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.listFoot
import io.github.xerootg.gemstone.ui.scrollBar
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.waiting
import io.github.xerootg.gemstone.ui.busyLabel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** How the Vikunja account stands, in one line. */
internal fun vikunjaLine(state: VikunjaAccount.State): String = when (state) {
    is VikunjaAccount.State.SignedIn -> "signed in as ${state.user}; your tasks show on the calendar page and in home's today"
    is VikunjaAccount.State.SignedOut -> state.line ?: "not signed in; your tasks would show on the calendar page and in home's today"
}

/**
 * Vikunja's page. Signed out: the server's address, then a way to sign in for each provider the
 * server offers (and a user name and password, where the server takes them). Signed in: who, the
 * project new tasks go to, and sign out. The address typed is kept through the page being rebuilt;
 * the providers found are asked for again.
 */
@Composable
fun VikunjaAccountScreen(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val vikunja = app.vikunja
    val state by vikunja.account.state.collectAsState()
    GemScreen("vikunja", contentTop = SettingsTop) {
        val list = rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize().imePadding().scrollBar(list),
            list,
            contentPadding = PaddingValues(top = gemUnits(SettingsLead), bottom = listFoot() + gemUnits(SettingsTail)),
        ) {
            when (val now = state) {
                // One item each, laid out as a column: the page is short, and its parts change together.
                is VikunjaAccount.State.SignedIn -> item(key = "signed in") { Column { SignedIn(vikunja, now) } }
                is VikunjaAccount.State.SignedOut -> item(key = "signed out") { Column { SignedOut(vikunja, now, open) } }
            }
        }
    }
}

@Composable
private fun SignedIn(vikunja: Vikunja, state: VikunjaAccount.State.SignedIn) {
    val todo = vikunja.todo
    val projects by todo.projects.collectAsState()
    val default by todo.defaultProject.collectAsState()
    val scope = rememberCoroutineScope()
    // The projects and the default project are read with the tasks.
    LaunchedEffect(Unit) { todo.refresh(manual = false) }
    val host = state.server.toHttpUrlOrNull()?.host ?: state.server
    Explain("signed in as ${state.user} through ${state.via}, at $host. your open tasks show under to-do on the calendar page, and those due today in home's today.", form = true)
    Explain("new tasks go to", top = 8f)
    Spacer(Modifier.height(gemUnits(8f)))
    ChoiceGroup {
        // Blocked only once vikunja has said none is set, not while that is still being read.
        SettingRow(
            "your default project",
            selected = state.project == 0L,
            blocked = if (default == 0L) "none is set in vikunja's own settings; pick a project below" else null,
            detail = if (default == null) "read from vikunja with your tasks" else projects.firstOrNull { it.id == default }?.title,
        ) {
            // Off the main thread: the account's lock is also held while a renewal seals its session.
            scope.launch(Dispatchers.IO) { vikunja.account.chooseProject(0) }
        }
        for (project in projects) {
            SettingRow(VikunjaTodo.pathOf(project, projects), selected = state.project == project.id) {
                scope.launch(Dispatchers.IO) { vikunja.account.chooseProject(project.id) }
            }
        }
    }
    if (projects.isEmpty()) Explain("your projects show here once they have been read.")
    Spacer(Modifier.height(gemUnits(16f)))
    val overlay = LocalOverlay.current
    SettingRow("sign out", detail = "ends this session at the server and forgets your tasks on this phone") {
        overlay.ask(Question("sign out of vikunja?", "sign out", "this session ends at the server and your tasks are forgotten on this phone.") {
            // Started even if the page goes in the same instant. Signing out turns this page into
            // the signed-out form, where signing in again starts.
            scope.launch(start = CoroutineStart.ATOMIC) { vikunja.signOut() }
        })
    }
}

@Composable
private fun SignedOut(vikunja: Vikunja, state: VikunjaAccount.State.SignedOut, open: (Screen, HeroOrigin?) -> Unit) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(state.server.orEmpty()) }
    var found by remember { mutableStateOf<Vikunja.LookUp.Found?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    state.line?.let { Explain(it, Modifier.announced(), form = true) }
    Explain("type the address of your vikunja server, then sign in the way it offers.", form = true)
    GemTextBox(address, { address = it; found = null; said = null }, "server address", kind = EntryKind.Address)
    // Always present, so what is below does not jump as the address is typed.
    Explain(if (address.isNotBlank() && ServerAddress.isPlain(address)) "not https: your sign-in and tasks cross the network unencrypted" else "", form = true)
    Explain(said.orEmpty(), Modifier.announced(), form = true)
    Spacer(Modifier.height(gemUnits(8f)))
    GemWideButton(GemIcon.Forward, if (busy) busyLabel("asking the server") else "find how to sign in", enabled = !busy && address.isNotBlank()) {
        busy = true
        said = null
        val asked = address
        scope.launch {
            val answer = vikunja.lookUp(asked)
            // An answer for an address changed since is dropped, so no way of signing in to one
            // server ever shows under another's address.
            if (address == asked) {
                when (answer) {
                    is Vikunja.LookUp.Found -> found = answer
                    is Vikunja.LookUp.Problem -> said = answer.line
                }
            }
            busy = false
        }
    }
    found?.let { ways ->
        Spacer(Modifier.height(gemUnits(16f)))
        for (provider in ways.providers) {
            SettingLink("sign in with ${provider.name.ifBlank { provider.key }}", title = "sign in") { open(Screen.VikunjaSignIn(ways, provider), it) }
        }
        if (ways.local) {
            SettingLink("sign in with a user name and password", title = "sign in", detail = "typed here and sent to your server; neither is kept") {
                open(Screen.VikunjaPassword(ways), it)
            }
        }
    }
}

/**
 * Signing in with a user name and password, for a server that takes them, and only when the
 * owner picks it. Both go to the server once and live only in this page's memory; a two-factor
 * code is asked for too, for an account that uses one.
 */
@Composable
fun VikunjaPasswordScreen(app: GemApp, found: Vikunja.LookUp.Found, done: () -> Unit) {
    val scope = rememberCoroutineScope()
    var user by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    GemScreen("sign in", contentTop = SettingsTop) {
        val list = rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize().imePadding().scrollBar(list),
            list,
            contentPadding = PaddingValues(top = gemUnits(SettingsLead), bottom = listFoot() + gemUnits(SettingsTail)),
        ) {
            item(key = "about") { Explain("your vikunja user name and password, as on its own sign-in page.", form = true) }
            item(key = "user") { GemTextBox(user, { user = it; said = null }, "user name", kind = EntryKind.Name) }
            item(key = "password") { GemTextBox(password, { password = it; said = null }, "password", kind = EntryKind.Secret) }
            item(key = "code") { GemTextBox(code, { code = it; said = null }, "two-factor code, if your account uses one", kind = EntryKind.Secret) }
            item(key = "status") { Explain(said.orEmpty(), Modifier.announced(), form = true) }
            item(key = "go") {
                Spacer(Modifier.height(gemUnits(8f)))
                GemWideButton(GemIcon.Forward, if (busy) busyLabel("signing in") else "sign in", enabled = !busy && user.isNotBlank() && password.isNotEmpty()) {
                    busy = true
                    said = null
                    scope.launch {
                        val problem = app.vikunja.signInWithPassword(found, user, password, code)
                        busy = false
                        if (problem == null) {
                            password = ""
                            code = ""
                            done()
                        } else {
                            said = problem
                        }
                    }
                }
            }
        }
    }
}

/**
 * The browser view, on the sign-in provider's own pages: the launcher injects nothing into them
 * and reads none of their fields, so the password never passes through it. It opens the
 * provider's page asking for a code to come back to the server's web pages with a fresh random
 * state. That return is caught before it loads (the web pages never see the code): its state is
 * checked, the view's data is wiped at once, and the code is traded with the server for a
 * session, which is sealed; [done] then returns to Vikunja's page. Leaving the page any way at all
 * wipes the view's data too, and a mark set before the view is made has the next start wipe it
 * if the app stops before then. The view is paused while the launcher is not in front.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun VikunjaSignInScreen(app: GemApp, found: Vikunja.LookUp.Found, provider: OidcProvider, done: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val main = remember { Handler(Looper.getMainLooper()) }
    var line by remember { mutableStateOf<String?>(null) }
    // Taken: the view is gone while the code is traded, and after a failure until tried again.
    var taken by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var signing by remember { mutableStateOf<Job?>(null) }
    val redirect = remember(found, provider) { VikunjaSignIn.redirectUri(found.frontend, provider) }
    // A new state for every attempt, so a code from an earlier one is never taken.
    val state = remember(attempt) { VikunjaSignIn.newState() }
    val webTheme = if (LocalPalette.current.isDark) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar
    // Backing out stops a code being traded at once, so nothing is kept and it never returns as if it had finished.
    val leaving = LocalTransition.current.departing
    LaunchedEffect(leaving) { if (leaving) signing?.cancel() }
    val departing by rememberUpdatedState(leaving)
    DisposableEffect(Unit) { onDispose { clearBrowserData(context) } }
    LifecycleResumeEffect(web) {
        web?.onResume()
        onPauseOrDispose { web?.onPause() }
    }

    // Main thread only. True when [url] was the return address, which must then never load.
    fun landed(view: WebView?, url: String, expected: String): Boolean {
        val landing = VikunjaSignIn.landing(url, redirect, expected)
        if (landing == VikunjaSignIn.Landing.NotYet) return false
        if (taken || departing || expected != state) return true
        taken = true
        view?.stopLoading()
        clearBrowserData(context, viewAlive = true)
        when (landing) {
            is VikunjaSignIn.Landing.Code -> {
                checking = true
                signing = scope.launch {
                    val problem = app.vikunja.signInWithCode(found, provider, landing.code, redirect)
                    checking = false
                    if (problem == null) done() else line = problem
                }
            }
            VikunjaSignIn.Landing.WrongState -> line = "the sign-in came back without this attempt's own mark, so it was not used. try again."
            is VikunjaSignIn.Landing.Refused -> line = "${provider.name.ifBlank { provider.key }} did not sign you in. try again."
            VikunjaSignIn.Landing.NotYet -> Unit
        }
        return true
    }

    GemScreen("sign in", contentTop = SettingsTop) {
        Spacer(Modifier.height(gemUnits(SettingsLead)))
        Explain(
            if (checking) waiting("signing in…") else line ?: "sign in on ${provider.name.ifBlank { provider.key }}'s own page below.",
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
        val start = VikunjaSignIn.authorizeUrl(provider, redirect, state)
        if (start == null) {
            Explain("the server gives an address for this provider that is not a web address.")
            return@GemScreen
        }
        key(attempt) {
            val expected = state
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
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val url = request.url.toString()
                                    return landed(view, url, expected) || !VikunjaSignIn.mayOpen(url)
                                }

                                // Navigations the call above does not hear (a form's post that
                                // redirects back) are caught here, off the main thread, and
                                // answered with nothing, so the return address is never asked.
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    if (!request.isForMainFrame) return null
                                    val url = request.url.toString()
                                    if (VikunjaSignIn.landing(url, redirect, expected) == VikunjaSignIn.Landing.NotYet) return null
                                    main.post { landed(web, url, expected) }
                                    return WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                                }
                            }
                            // Only once the last attempt's cookies are gone.
                            val view = this
                            if (!clearBrowserData(context.applicationContext, viewAlive = true) { view.loadUrl(start) }) line = NoWebView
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
