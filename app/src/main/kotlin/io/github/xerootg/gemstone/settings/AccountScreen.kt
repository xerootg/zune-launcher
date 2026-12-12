package io.github.xerootg.gemstone.settings

import io.github.xerootg.gemstone.ui.Question
import io.github.xerootg.gemstone.ui.LocalOverlay
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalContext
import io.github.xerootg.gemstone.automation.PhoneNetworks
import io.github.xerootg.gemstone.automation.sameWifi
import io.github.xerootg.gemstone.automation.wifiNames
import io.github.xerootg.gemstone.ui.scrollBar
import android.os.Build
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.motion.LocalFinish
import io.github.xerootg.gemstone.sources.Account
import io.github.xerootg.gemstone.sources.ServerAddress
import io.github.xerootg.gemstone.ui.EntryKind
import io.github.xerootg.gemstone.ui.GemIcon
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.GemTextBox
import io.github.xerootg.gemstone.ui.GemWideButton
import io.github.xerootg.gemstone.ui.listFoot
import io.github.xerootg.gemstone.ui.gemUnits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.busyLabel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/** The header word of the page that adds a server, whichever kind the row that opened it named. */
internal const val AddServer = "add a server"

/**
 * Signing in to a server of [kind]: its address, the user name, and a password, or for a
 * Subsonic server such as Navidrome or an Audiobookshelf server an API key instead. A Jellyfin
 * server takes a password only, exchanged for a token. A gpodder sync server takes a password
 * only, which is kept sealed since its API has no lasting token, and the name this phone goes by
 * there. A Home Assistant server, for the automation page, takes no user name, only a long-lived
 * access token, kept sealed, with an optional second address on the home network and the home
 * Wi-Fi networks it is tried on, and an Immich server, for the pictures page, likewise only an API key
 * made in Immich. A new account when [id] is null, otherwise the saved one, whose address, user name and
 * device name are filled in; the password is always typed afresh, since it is never shown, except
 * that a saved Home Assistant server keeps its token when the box is left empty, since Home
 * Assistant shows a token only once.
 * Signing in proves the sign-in with the server before anything is saved, and the page says in
 * one line why when it does not work. What is typed lives only in this page's memory.
 */
@Composable
fun AccountScreen(app: GemApp, id: String?, kind: String) {
    val accounts by app.sources.accounts.collectAsState()
    val existing = remember(id) { accounts.firstOrNull { it.id == id } }
    val finish = LocalFinish.current
    val overlay = LocalOverlay.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(existing?.address.orEmpty()) }
    var user by remember { mutableStateOf(existing?.user.orEmpty()) }
    var secret by remember { mutableStateOf("") }
    // Home Assistant's address on the home network, and the Wi-Fi networks it is tried on.
    var home by remember { mutableStateOf(existing?.homeAddress.orEmpty()) }
    var homeWifi by remember { mutableStateOf(existing?.homeWifi?.joinToString(", ").orEmpty()) }
    val jellyfin = kind == Account.JELLYFIN
    val audiobookshelf = kind == Account.AUDIOBOOKSHELF
    val gpodder = kind == Account.GPODDER
    // A Home Assistant server takes a long-lived access token and no user name.
    val homeAssistant = kind == Account.HOME_ASSISTANT
    // An Immich server takes an API key made there, and no user name either.
    val immich = kind == Account.IMMICH
    // Named after the phone until the owner names it otherwise.
    var device by remember { mutableStateOf(existing?.device?.takeIf { it.isNotEmpty() } ?: Build.MODEL.lowercase()) }
    var useKey by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val secretName = when {
        homeAssistant -> "long-lived access token"
        useKey || immich -> "api key"
        else -> "password"
    }
    // What still has to be typed before signing in can work, said where the button is greyed.
    val missing = when {
        address.isBlank() -> "type the server address to sign in"
        !useKey && !homeAssistant && !immich && user.isBlank() -> "type the user name to sign in"
        // A saved Home Assistant server keeps its token when the box is left empty.
        secret.isEmpty() && !(homeAssistant && existing != null) -> "type the $secretName to sign in"
        gpodder && device.isBlank() -> "type a device name to sign in"
        else -> null
    }
    val ready = !busy && missing == null

    // Opened from the media sources, it starts where every settings page does.
    GemScreen(existing?.label ?: AddServer, contentTop = SettingsTop) {
        val list = rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize().imePadding().scrollBar(list),
            list,
            contentPadding = PaddingValues(top = gemUnits(SettingsLead), bottom = listFoot() + gemUnits(SettingsTail)),
        ) {
            item(key = "about") {
                Explain(
                    when {
                        jellyfin -> "a jellyfin server, for films and television"
                        audiobookshelf -> "an audiobookshelf server, for audiobooks and podcasts"
                        gpodder -> "a gpodder sync server, such as gpodder.net or one of your own, to keep podcast subscriptions and places in step with other apps"
                        homeAssistant -> "a home assistant server, for its scenes and door locks on the automation page"
                        immich -> "an immich server, for your albums and timeline on the pictures page"
                        else -> "a server with the subsonic api, such as navidrome"
                    },
                    form = true,
                )
            }
            item(key = "address") {
                GemTextBox(address, { address = it; problem = null }, "server address", kind = EntryKind.Address)
            }
            item(key = "plain") {
                // Always present, so the boxes below do not jump as the address is typed.
                Explain(
                    when {
                        !ServerAddress.isPlain(address) -> ""
                        homeAssistant -> "not https: the token and every action cross the network unencrypted"
                        immich -> "not https: the key and your pictures cross the network unencrypted"
                        else -> "not https: the sign-in and what you play cross the network unencrypted"
                    },
                    form = true,
                )
            }
            if (!homeAssistant && !immich) item(key = "user") {
                GemTextBox(
                    user,
                    { user = it; problem = null },
                    if (useKey) "user name, only to show beside the server" else "user name",
                    kind = EntryKind.Name,
                )
            }
            item(key = "way") {
                // Jellyfin and gpodder servers have no key a user can make for themselves: the
                // choice stays in its place, greyed, saying so.
                val way = when {
                    homeAssistant -> "a long-lived access token"
                    immich -> "an api key, kept sealed on this phone"
                    jellyfin -> "a password, exchanged for a token and then forgotten; jellyfin signs in no other way here"
                    gpodder -> "a password, kept sealed on this phone"
                    audiobookshelf && useKey -> "an api key made on the server under settings, api keys; tap for a password"
                    audiobookshelf -> "a password, exchanged for a token and then forgotten; tap for an api key"
                    useKey -> "an api key made on the server, for servers that offer them; tap for a password"
                    else -> "a password, exchanged for a token where the server allows it; tap for an api key"
                }
                val fixed = jellyfin || gpodder || homeAssistant || immich
                SettingRow(
                    "sign in with",
                    detail = way.takeUnless { fixed },
                    blocked = way.takeIf { fixed },
                ) { useKey = !useKey; problem = null }
            }
            // The longer explanations go in a note, which has room for three lines.
            if (homeAssistant || gpodder || immich) item(key = "wayNote") {
                Explain(
                    when {
                        homeAssistant -> "make one in home assistant on your profile page, under security, and paste it below"
                        immich -> "make one in immich under account settings, api keys, and paste it below"
                        else -> "the gpodder api signs every call with it and has no lasting token"
                    },
                    form = true,
                )
            }
            item(key = "secret") {
                val label = if (homeAssistant && existing != null) "$secretName (empty keeps the current one)" else secretName
                GemTextBox(secret, { secret = it; problem = null }, label, kind = EntryKind.Secret)
            }
            if (gpodder) {
                item(key = "device") {
                    GemTextBox(device, { device = it; problem = null }, "device name, as this phone shows on the server", kind = EntryKind.Name)
                }
            }
            if (homeAssistant) {
                item(key = "home") {
                    GemTextBox(home, { home = it; problem = null }, "home network address (optional)", kind = EntryKind.Address)
                }
                item(key = "homeNote") {
                    // Always present, so the boxes below do not jump as the address is typed.
                    Explain(homeNote(home, homeWifi), form = true)
                }
                item(key = "homeWifi") {
                    GemTextBox(homeWifi, { homeWifi = it; problem = null }, "home wi-fi names, between commas (optional)", kind = EntryKind.Exact)
                }
                item(key = "wifiAccess") { WifiNameAccessRow(app, named = wifiNames(homeWifi).isNotEmpty()) }
                item(key = "thisWifi") {
                    ThisWifiRow(app, wifiNames(homeWifi)) { name ->
                        homeWifi = wifiNames((wifiNames(homeWifi) + name).joinToString(",")).joinToString(", ")
                        problem = null
                    }
                }
            }
            item(key = "status") {
                // Above the button, where it stays in sight with the keyboard up: why signing in
                // failed, or what it still needs. Always present, so the button does not jump.
                Explain(problem ?: missing.takeUnless { busy }.orEmpty(), form = true)
            }
            item(key = "go") {
                Spacer(Modifier.height(gemUnits(8f)))
                GemWideButton(GemIcon.Add, if (busy) busyLabel("signing in") else "sign in", enabled = ready) {
                    busy = true
                    problem = null
                    scope.launch {
                        problem = when {
                            jellyfin -> app.sources.signInJellyfin(existing?.id, address, user.trim(), secret)
                            audiobookshelf -> app.sources.signInAudiobookshelf(existing?.id, address, user.trim(), secret, useKey)
                            gpodder -> app.sources.signInGpodder(existing?.id, address, user.trim(), secret, device)
                            homeAssistant -> app.automation.signIn(existing?.id, address, secret, home, wifiNames(homeWifi))
                            immich -> app.sources.signInImmich(existing?.id, address, secret)
                            else -> app.sources.signInSubsonic(existing?.id, address, user.trim(), secret, useKey)
                        }
                        busy = false
                        if (problem == null) {
                            secret = ""
                            finish()
                        }
                    }
                }
            }
            if (existing != null) {
                item(key = "out") {
                    SettingRow("sign out", detail = "forgets this server and its sign-in on this phone") {
                        overlay.ask(Question("sign out of this server?", "sign out", "this server and its sign-in are forgotten on this phone.") {
                            app.sources.remove(existing.id)
                            finish()
                        })
                    }
                }
            }
        }
    }
}

/**
 * The note under the home network address: what it is for, and a warning where it is plain http
 * tried on every network, since another network can have a device at the same address.
 */
private fun homeNote(home: String, homeWifi: String): String = when {
    home.isBlank() -> "tried along with the address above, so scenes and locks keep working while the home's internet is down; leave it empty to use only the address above"
    ServerAddress.isPlain(home) && wifiNames(homeWifi).isEmpty() ->
        "not https, and no home wi-fi named: on another network, a device at this address would be sent the token"
    ServerAddress.isPlain(home) -> "not https: the token and every action cross the home network unencrypted"
    else -> "tried along with the address above; whichever answers as home assistant first is used"
}

/**
 * The row that lets the launcher read the Wi-Fi name, which Android allows only with location
 * access (and only while location is on), so the home network address is tried only on the home
 * Wi-Fi networks named, and so the row below can fill in the name. Greyed once allowed. When
 * asking can show nothing more (refused for good), it opens the launcher's page in system
 * settings instead.
 */
@Composable
private fun WifiNameAccessRow(app: GemApp, named: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val allowed = readOnResume { PhoneNetworks.canReadNames(context) }
    val permission = Manifest.permission.ACCESS_FINE_LOCATION
    // Whether access came is read on coming back, as the question's own screen closes; the answer
    // is kept here, and whether it counts as a refusal (see refusedOnce).
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        app.prefs.noteAnswer(permission, answers[permission] == true, activity?.shouldShowRequestPermissionRationale(permission) == true)
    }
    SettingRow(
        "read the wi-fi name",
        modifier,
        detail = if (named) {
            "android allows it only with location access; until then the home network address is tried on every network"
        } else {
            "takes location access; it matters once a home wi-fi is named, and lets the row below fill in the name"
        },
        blocked = when {
            allowed && named -> "allowed: the home network address is tried only on the wi-fi named, while location is on"
            allowed -> "allowed: name a home wi-fi, or tap use this wi-fi below"
            else -> null
        },
    ) {
        val canAsk = !app.prefs.hasRefused(permission) || activity?.shouldShowRequestPermissionRationale(permission) == true
        if (canAsk) {
            // Android asks for precise location only together with approximate.
            ask.launch(arrayOf(permission, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/**
 * The row that adds the Wi-Fi network the phone is on now to the home Wi-Fi names, spelled
 * exactly as the phone reads it, so a name typed slightly wrong does not keep the home network
 * address from being tried at home. Its line shows the name read now; greyed, saying why, while
 * no name can be read, or once it is among [named]. A name with a comma in it cannot be kept,
 * since the names are kept between commas. Spaces around a name are dropped here as everywhere
 * names are kept and compared (see [sameWifi]), so the name added still matches the network.
 */
@Composable
private fun ThisWifiRow(app: GemApp, named: List<String>, modifier: Modifier = Modifier, add: (String) -> Unit) {
    val context = LocalContext.current
    // Read again now and then: the phone may join another network, and a name just allowed comes a moment later.
    val now by produceState<String?>(null) {
        while (true) {
            value = if (PhoneNetworks.canReadNames(context)) withContext(Dispatchers.IO) { app.automation.networks.now().wifi?.name } else null
            delay(1000)
        }
    }
    val name = now
    SettingRow(
        "use this wi-fi",
        modifier,
        detail = name?.let { "on $it now" },
        blocked = when {
            !PhoneNetworks.canReadNames(context) -> "allow reading the wi-fi name above first"
            name == null -> "no wi-fi name can be read now: join the home wi-fi, with location on"
            named.any { sameWifi(it, name) } -> "on $name now, which is already named"
            ',' in name -> "on $name now, whose name has a comma, which cannot be kept here"
            wifiNames(name).isEmpty() -> "on a wi-fi whose name is only spaces, which cannot be kept here"
            else -> null
        },
    ) { name?.let(add) }
}
