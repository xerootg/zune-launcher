package io.github.xerootg.gemstone.chats

import io.github.xerootg.gemstone.ui.Question
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.LocalOpen
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.apps.AppIcon
import io.github.xerootg.gemstone.apps.pinAction
import io.github.xerootg.gemstone.contacts.AppPresence
import io.github.xerootg.gemstone.contacts.entryOf
import io.github.xerootg.gemstone.data.AppEntry
import io.github.xerootg.gemstone.data.Pin
import io.github.xerootg.gemstone.home.InitialTile
import io.github.xerootg.gemstone.ui.AllLines
import io.github.xerootg.gemstone.ui.BadgeShare
import io.github.xerootg.gemstone.ui.Badged
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.OverlayState
import io.github.xerootg.gemstone.ui.RowPicture
import io.github.xerootg.gemstone.ui.RowPictureLarge
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.rememberReturns

/** The owner's name for a link on its initial, with [entry]'s icon on the corner while app icons are on. */
@Composable
private fun ChatPicture(app: GemApp, name: String, entry: AppEntry?, size: Float) {
    Badged(size, { InitialTile(name, size) }, entry?.takeIf { app.prefs.showIcons }?.let { { AppIcon(app.apps, it, gemUnits(size * BadgeShare)) } })
}

/**
 * A pinned conversation link on the quick list: the owner's name for it and the app ("ana ·
 * discord"), what it names under it, the name's initial with the app's icon on its corner. A tap
 * opens it in the app. Looked at afresh whenever the launcher comes back to the front or the apps
 * change; one whose link is gone, whose app is not installed or whose links cannot be read stays,
 * greyed, with a line saying why, and a tap then opens its menu, as a hold always does. One whose
 * app is only turned off says it opens once the app is on again, and a tap looks again rather
 * than offering removal. A screen reader hears the name, the app and the line as words.
 */
@Composable
fun ChatLinkPinRow(app: GemApp, pin: Pin.ChatLink) {
    val overlay = LocalOverlay.current
    val palette = LocalPalette.current
    val open = LocalOpen.current
    val context = LocalContext.current
    val apps by app.apps.apps.collectAsState()
    val links by app.chatLinks.store.items.collectAsState()
    val unreadable by app.chatLinks.store.unreadable.collectAsState()
    val returns = rememberReturns()
    var tries by remember(pin) { mutableIntStateOf(0) }
    val chatApp = ChatApp.byId(pin.app)
    // An app turned off leaves the apps list as an uninstalled one does, so the phone is asked
    // which; each look starts unknown, so a stale answer never offers to remove a working pin.
    val presence by key(chatApp, apps, returns, tries) {
        produceState<Map<String, AppPresence>?>(null) {
            value = chatApp?.packages.orEmpty().associateWith { app.contactApps.presence(it) }
        }
    }
    val known = presence
    val state = if (known == null) ChatPinState.Reading else chatPinState(pin, links, unreadable) { known[it] ?: AppPresence.Missing }
    val ready = state as? ChatPinState.Ready
    val link = ready?.link ?: links?.firstOrNull { it.id == pin.id }
    val name = link?.name ?: pin.name
    val title = chatTitle(name, pin.app)
    val entry = (ready?.pkg ?: chatApp?.packages?.firstOrNull { pkg -> entryOf(apps, pkg) != null })?.let { entryOf(apps, it) }
    val blocked = chatPinLine(state, pin.app)
    val line = blocked ?: ready?.target?.kind
    val menu = {
        val edit = link?.let { MenuAction("edit link") { open(Screen.ChatLinkForm(it.id)) } }
        overlay.show(title, listOfNotNull(edit, MenuAction("unpin from home") { app.prefs.unpin(pin) }))
    }
    GemRow(
        title = title,
        detail = line,
        detailLines = if (blocked != null) AllLines else 2,
        titleColor = if (blocked != null) palette.faint else Color.Unspecified,
        leading = { ChatPicture(app, name, entry, RowPicture) },
        onLongClick = menu,
        description = listOfNotNull(name, pin.app, line).joinToString(", "),
        clickLabel = when {
            ready != null -> "open"
            state == ChatPinState.AppOff || state == ChatPinState.Reading -> "try again"
            else -> "show options"
        },
        onClick = {
            when {
                ready != null -> openLink(app, overlay, context, ready, pin)
                // Neither says the pin is done with: the tap looks again.
                state == ChatPinState.AppOff || state == ChatPinState.Reading -> tries++
                else -> menu()
            }
        },
    )
}

/**
 * Opens [ready] on the owner's tap. One its app will not take opens a menu saying so, in place of
 * a tap that seems to do nothing, with the choice to unpin it where it is pinned.
 */
private fun openLink(app: GemApp, overlay: OverlayState, context: Context, ready: ChatPinState.Ready, pin: Pin.ChatLink) {
    if (openChatLink(context, ready.target, ready.pkg)) {
        entryOf(app.apps.apps.value, ready.pkg)?.let { app.prefs.noteLaunch(it.key) }
    } else {
        val failed = MenuAction(ready.link.name, blocked = "${ready.link.app} would not open this just now") {}
        overlay.show(chatTitle(ready.link.name, ready.link.app), listOfNotNull(failed, pinAction(app, pin).takeIf { app.prefs.isPinned(pin) }))
    }
}

/**
 * A saved conversation link among its app's conversations ([entry]'s), in the look of a person in
 * an inbox: the owner's name for it on its initial with the app's icon, and what it names under
 * it. A tap opens it in that app; holding offers pin to home, edit and remove (done by the store,
 * so the row going away mid-way never leaves a pin behind). A link this version
 * no longer reads stays, greyed, saying so.
 */
@Composable
fun ChatLinkRow(app: GemApp, link: ChatLink, entry: AppEntry, modifier: Modifier = Modifier) {
    val overlay = LocalOverlay.current
    val palette = LocalPalette.current
    val open = LocalOpen.current
    val context = LocalContext.current
    val pin = chatPin(link)
    val target = link.target
    val menu = {
        overlay.show(
            link.name,
            listOf(
                pinAction(app, pin),
                MenuAction("edit link") { open(Screen.ChatLinkForm(link.id)) },
                MenuAction("remove") {
                    overlay.ask(Question("remove ${link.name}?", "remove it", LinkLost) { app.chatLinks.remove(link.id) })
                },
            ),
        )
    }
    GemRow(
        title = link.name,
        modifier = modifier,
        detail = target?.kind ?: NOT_READ,
        detailLines = if (target == null) AllLines else 2,
        titleColor = if (target == null) palette.faint else Color.Unspecified,
        leading = { ChatPicture(app, link.name, entry, RowPictureLarge) },
        pictureRow = true,
        quick = true,
        onLongClick = menu,
        onClick = {
            val ready = target?.let { ChatPinState.Ready(link, it, entry.component.packageName) }
            if (ready == null) menu() else openLink(app, overlay, context, ready, pin)
        },
    )
}

/** What removing a link loses, as its confirmation says. */
const val LinkLost = "its link is lost."

/** The line for a saved link this version can no longer read as a conversation link. */
const val NOT_READ = "hold to edit or remove: this link no longer reads as a conversation link"
