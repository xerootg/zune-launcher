package io.github.xerootg.gemstone.settings

import io.github.xerootg.gemstone.ui.Question
import io.github.xerootg.gemstone.ui.LocalOverlay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.nextcloud.Nextcloud
import io.github.xerootg.gemstone.nextcloud.NextcloudLoginFlow
import io.github.xerootg.gemstone.sources.ServerAddress
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.busyLabel
import io.github.xerootg.gemstone.ui.waiting
import io.github.xerootg.gemstone.ui.EntryKind
import io.github.xerootg.gemstone.ui.GemIcon
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.GemTextBox
import io.github.xerootg.gemstone.ui.GemWideButton
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.listFoot
import io.github.xerootg.gemstone.ui.scrollBar
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** How the Nextcloud account stands, in one line. */
internal fun nextcloudLine(phase: Nextcloud.Phase): String = when (phase) {
    is Nextcloud.Phase.SignedIn -> "signed in as ${phase.displayName.ifBlank { phase.loginName }}"
    is Nextcloud.Phase.SignedOut -> phase.line ?: "not signed in"
    is Nextcloud.Phase.Starting, is Nextcloud.Phase.Waiting, is Nextcloud.Phase.Finishing -> "signing in"
}

/**
 * Whether editing the address in [phase] stops the sign-in: one waiting on the old address, or a
 * start still being asked, so its answer can never open the old server's page.
 */
internal fun editStops(phase: Nextcloud.Phase): Boolean = phase is Nextcloud.Phase.Waiting || phase is Nextcloud.Phase.Starting

/**
 * The address field as the page shows it, for [typed] in [phase]: what it reads, whether it can be
 * edited, and whether it warns of plain http. While a grant is being kept it reads the server
 * being finished, fixed, so the account cannot be kept under an address it did not come from;
 * while waiting the warning follows the server asked; otherwise the field is the owner's.
 */
internal data class AddressField(val text: String, val editable: Boolean, val plainHttp: Boolean)

internal fun addressField(phase: Nextcloud.Phase, typed: String): AddressField = when (phase) {
    is Nextcloud.Phase.Finishing -> AddressField(phase.server, false, ServerAddress.isPlain(phase.server))
    is Nextcloud.Phase.Waiting -> AddressField(typed, true, phase.plainHttp)
    else -> AddressField(typed, true, typed.isNotBlank() && ServerAddress.isPlain(typed))
}

/**
 * Nextcloud's page, drawn from one snapshot of the account. Signed out: the server's address, and
 * signing in on the server's own page in the owner's browser, which may go through whatever
 * sign-in the server uses; the page waits there until access is granted. Signed in: who, at which
 * server and version, and sign out. Either way, any app password the server did not hear deleted,
 * with asking again and letting it go. The address typed is kept through the page being rebuilt.
 */
@Composable
fun NextcloudAccountScreen(app: GemApp) {
    val nextcloud = app.nextcloud
    val snapshot by nextcloud.state.collectAsState()
    // Each time the page opens, so a name or version changed at the server shows, and each deletion owed is asked again.
    LaunchedEffect(Unit) { nextcloud.refresh() }
    GemScreen("nextcloud", contentTop = SettingsTop) {
        val list = rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize().imePadding().scrollBar(list),
            list,
            contentPadding = PaddingValues(top = gemUnits(SettingsLead), bottom = listFoot() + gemUnits(SettingsTail)),
        ) {
            // One item each, laid out as a column: the page is short, and its parts change together.
            when (val phase = snapshot.phase) {
                is Nextcloud.Phase.SignedIn -> item(key = "signed in") { Column { SignedIn(nextcloud, snapshot, phase) } }
                else -> item(key = "signed out") { Column { SignedOut(nextcloud, snapshot) } }
            }
            if (snapshot.cleanups.isNotEmpty()) item(key = "cleanups") { Column { Cleanups(nextcloud, snapshot.cleanups) } }
        }
    }
}

@Composable
private fun SignedIn(nextcloud: Nextcloud, snapshot: Nextcloud.Snapshot, state: Nextcloud.Phase.SignedIn) {
    val host = hostOf(state.server)
    val who = if (state.displayName.isBlank() || state.displayName == state.loginName) state.loginName else "${state.displayName} (${state.loginName})"
    Explain("signed in as $who at $host.", form = true)
    // Not read, and the read failed: the line below says why, with nothing said to be under way.
    if (state.version.isNotBlank() || snapshot.trouble == null) Explain(if (state.version.isBlank()) waiting("reading the server's version…") else "nextcloud ${state.version}", form = true)
    snapshot.trouble?.let { Explain(it, Modifier.announced(), form = true) }
    Spacer(Modifier.height(gemUnits(16f)))
    val overlay = LocalOverlay.current
    SettingRow("sign out", detail = "deletes this phone's app password at the server and here") {
        overlay.ask(Question("sign out of nextcloud?", "sign out", "this phone's app password is deleted at the server and here.") { nextcloud.signOut() })
    }
}

@Composable
private fun SignedOut(nextcloud: Nextcloud, snapshot: Nextcloud.Snapshot) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val phase = snapshot.phase
    val waiting = phase as? Nextcloud.Phase.Waiting
    val finishing = phase as? Nextcloud.Phase.Finishing
    val signedOut = phase as? Nextcloud.Phase.SignedOut
    var address by rememberSaveable { mutableStateOf(signedOut?.server ?: waiting?.server.orEmpty()) }
    var said by remember { mutableStateOf<String?>(null) }
    val noBrowser = "no app on this phone opens web pages, so the server's sign-in page cannot be shown"
    // A wait picked up after the launcher was closed shows the server it is asking, with its
    // plain-http warning; one the owner typed is left as typed. A grant being kept leaves the
    // field on its server, so it still reads that if keeping it fails.
    LaunchedEffect(waiting?.server ?: finishing?.server) {
        val server = waiting?.server ?: finishing?.server ?: return@LaunchedEffect
        if (NextcloudLoginFlow.server(address)?.toString() != server) address = server
    }
    // The server to sign in again at, once the launcher has said it (it may start after the page
    // is drawn); into an empty field only, so nothing the owner typed is replaced.
    LaunchedEffect(signedOut?.server) {
        val server = signedOut?.server ?: return@LaunchedEffect
        if (address.isBlank()) address = server
    }
    // Why the account was signed out; not while a sign-in is under way, as that is already the answer to it.
    signedOut?.line?.let { Explain(it, Modifier.announced(), form = true) }
    Explain(
        "type the address of your nextcloud server, then sign in on its own page in your browser. this phone gets an app password of its own, listed as gemstone under devices & sessions in nextcloud's security settings.",
        form = true,
    )
    // A new address lets go of any line about the last try, and stops a sign-in waiting on the
    // old one, so neither the lines nor the plain-http warning speak of an address no longer shown.
    val field = addressField(phase, address)
    val edit = { typed: String ->
        // Read-only while a grant is kept; checked again here, as a key may still arrive.
        if (addressField(nextcloud.state.value.phase, typed).editable) {
            address = typed
            said = null
            nextcloud.dismissEnded()
            if (editStops(nextcloud.state.value.phase)) nextcloud.stopSignIn()
        }
    }
    GemTextBox(field.text, edit, "server address", kind = EntryKind.Address, readOnly = !field.editable)
    // Always present, so what is below does not jump as the address is typed.
    Explain(if (field.plainHttp) "not https: your app password crosses the network unencrypted" else "", form = true)
    Explain((said ?: snapshot.ended).orEmpty(), Modifier.announced(), form = true)
    Spacer(Modifier.height(gemUnits(8f)))
    when (phase) {
        is Nextcloud.Phase.Waiting -> {
            Explain("waiting for you to grant access in the browser. this page signs in by itself once you have; the server keeps the sign-in open for twenty minutes.", Modifier.announced(), form = true)
            Spacer(Modifier.height(gemUnits(16f)))
            SettingRow("open the sign-in page again") { if (!openPage(context, phase.page)) said = noBrowser }
            SettingRow("stop signing in") { nextcloud.stopSignIn() }
        }
        is Nextcloud.Phase.Finishing -> Explain(waiting("access granted: keeping this phone's app password…"), Modifier.announced(), form = true)
        else -> {
            val asking = phase is Nextcloud.Phase.Starting
            GemWideButton(GemIcon.Forward, if (asking) busyLabel("asking the server") else "sign in in the browser", enabled = !asking && address.isNotBlank()) {
                said = null
                val asked = address
                scope.launch {
                    val start = nextcloud.startSignIn(asked)
                    when {
                        start is Nextcloud.Start.Dropped -> {}
                        // The address was changed while the server was asked: that sign-in is not for it.
                        address != asked -> nextcloud.stopSignIn()
                        start is Nextcloud.Start.Open -> if (!openPage(context, start.page)) {
                            nextcloud.stopSignIn()
                            said = noBrowser
                        }
                        start is Nextcloud.Start.Problem -> said = start.line
                    }
                }
            }
        }
    }
}

/** App passwords the server did not hear deleted: each says where, with asking again where this phone still can, and letting it go. */
@Composable
private fun Cleanups(nextcloud: Nextcloud, cleanups: List<Nextcloud.Cleanup>) {
    for (owed in cleanups) {
        Spacer(Modifier.height(gemUnits(16f)))
        Explain(Nextcloud.cleanupLine(hostOf(owed.server), owed.canRetry), Modifier.announced(), form = true)
        if (owed.canRetry) SettingRow("ask the server again") { nextcloud.retryCleanup(owed.id) }
        SettingRow("removed by hand", detail = "stops asking for this one") { nextcloud.dismissCleanup(owed.id) }
    }
}

private fun hostOf(server: String) = server.toHttpUrlOrNull()?.host ?: server
