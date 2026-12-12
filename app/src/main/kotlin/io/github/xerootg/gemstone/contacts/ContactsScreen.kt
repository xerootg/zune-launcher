package io.github.xerootg.gemstone.contacts

import io.github.xerootg.gemstone.ui.AllLines
import io.github.xerootg.gemstone.ui.scrubberWidth
import io.github.xerootg.gemstone.ui.scrollBar
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import android.content.pm.ShortcutInfo
import io.github.xerootg.gemstone.data.AppEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.xerootg.gemstone.GemApp
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import io.github.xerootg.gemstone.email.MailAccount
import io.github.xerootg.gemstone.email.MailView
import io.github.xerootg.gemstone.email.writeEntries
import io.github.xerootg.gemstone.email.rememberMail
import io.github.xerootg.gemstone.email.writeFrom
import io.github.xerootg.gemstone.ui.rememberReturns
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.Alignment
import io.github.xerootg.gemstone.ui.JumpMarker
import io.github.xerootg.gemstone.ui.LetterIndex
import io.github.xerootg.gemstone.ui.LetterRow
import io.github.xerootg.gemstone.ui.Lettered
import io.github.xerootg.gemstone.ui.lettered
import io.github.xerootg.gemstone.ui.rememberLetterJump
import io.github.xerootg.gemstone.data.Contact
import io.github.xerootg.gemstone.data.ContactMethods
import io.github.xerootg.gemstone.data.Pin
import io.github.xerootg.gemstone.ui.MarkerShape
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.OverlayState
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.music.ListGap
import io.github.xerootg.gemstone.ui.Status

private fun pinOf(contact: Contact) = Pin.Contact(contact.lookup, contact.id, contact.name)

private fun contactActions(app: GemApp, overlay: OverlayState, contact: Contact) {
    val pin = pinOf(contact)
    overlay.show(
        contact.name,
        listOf(
            MenuAction(if (app.prefs.isPinned(pin)) "unpin from home" else "pin to home") { app.prefs.togglePin(pin) },
            MenuAction("open contact card") { app.contacts.openCard(contact) },
        ),
    )
}

@Composable
fun ContactsScreen(app: GemApp, requestAccess: () -> Unit, onOpen: (Contact) -> Unit) {
    val granted by app.contacts.granted.collectAsState()
    val contacts by app.contacts.contacts.collectAsState()
    val palette = LocalPalette.current
    GemScreen("contacts", contentTop = 65f) {
        if (!granted) {
            GemRow(
                title = "allow contacts access",
                detail = "needed to list your contacts here",
                detailLines = AllLines,
                onClick = requestAccess,
            )
            return@GemScreen
        }
        val favourites = remember(contacts) { contacts.filter { it.starred } }
        GemPivot(listOf("all", "favorites")) { page ->
            val shown = if (page == 0) contacts else favourites
            if (shown.isEmpty()) {
                Status(if (page == 0) "no contacts on this phone" else "star a contact to see it here", Modifier.padding(top = gemUnits(ListGap)))
            } else {
                ContactList(app, shown, grouped = page == 0, onOpen = onOpen)
            }
        }
    }
}

@Composable
private fun ContactList(app: GemApp, contacts: List<Contact>, grouped: Boolean, onOpen: (Contact) -> Unit) {
    val overlay = LocalOverlay.current
    val listState = rememberLazyListState()
    // Gathered by letter as the library lists are, so names the system sorts after Z (other
    // alphabets) join the one '#' group the index reaches. The starred page has no markers.
    val list = remember(contacts, grouped) {
        if (grouped) {
            lettered(contacts, Contact::name) { "c${it.id}" }
        } else {
            Lettered(contacts.map { LetterRow.Item(it, "c${it.id}") })
        }
    }
    val jump = rememberLetterJump(list, null, listState::requestScrollToItem)
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(end = if (grouped) scrubberWidth() else 0.dp).then(if (grouped) Modifier else Modifier.scrollBar(listState)),
            contentPadding = WindowInsets.navigationBars.asPaddingValues(),
        ) {
            items(list.rows, key = { it.key }) { row ->
                when (row) {
                    is LetterRow.Header -> JumpMarker(row.letter, MarkerShape.Row, jump)
                    is LetterRow.Item -> {
                        val contact = row.item
                        GemRow(
                            title = contact.name,
                            onLongClick = { contactActions(app, overlay, contact) },
                            quick = true,
                            onClick = { onOpen(contact) },
                        )
                    }
                }
            }
        }
        if (grouped) LetterIndex(jump, Modifier.align(Alignment.CenterEnd).navigationBarsPadding())
    }
}

/**
 * A contact's page: call, text and email rows, then the ways apps reach them (a chat or a call
 * an app added to the contact, and the conversations apps offer with them), then pinning and
 * the contact card. The apps' ways are read again on each return, as an app may have changed them meanwhile.
 */
@Composable
fun ContactDetailScreen(app: GemApp, contact: Contact) {
    val methods by produceState<ContactMethods?>(null, contact.id) { value = app.contacts.methods(contact.id) }
    val returns = rememberReturns()
    val changed by app.shortcuts.changed.collectAsState()
    val apps by app.apps.apps.collectAsState()
    // Null until first read, so the page comes in whole; a later read keeps the old rows meanwhile.
    val appMethods by produceState<List<AppMethod>?>(null, contact.id, returns) { value = app.contactApps.of(contact.id) }
    val talks by produceState<List<Pair<AppEntry, ShortcutInfo>>?>(null, contact.id, changed, returns, apps) {
        value = withContext(Dispatchers.IO) {
            app.shortcuts.conversationsWith(contact.lookup, contact.id).mapNotNull { info -> entryOf(apps, info.`package`)?.let { it to info } }
        }
    }
    val pin = pinOf(contact)
    val mail = rememberMail(app)
    val overlay = LocalOverlay.current
    val context = LocalContext.current
    GemScreen(contact.name.lowercase()) {
        val list = rememberLazyListState()
        LazyColumn(Modifier.fillMaxSize().scrollBar(list), list, contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            val loaded = methods ?: return@LazyColumn
            val viaApps = appMethods ?: return@LazyColumn
            val conversations = talks ?: return@LazyColumn
            for ((label, number) in loaded.phones) {
                item {
                    GemRow("call $label", detail = number) { app.contacts.dial(number) }
                }
                item {
                    GemRow("text $label", detail = number) { app.contacts.text(number) }
                }
            }
            for ((label, address) in loaded.emails) {
                item {
                    // Held, each mail account offers to write to the address from it.
                    GemRow(
                        "email $label",
                        detail = address,
                        onLongClick = mail.shown.takeIf { it.isNotEmpty() }?.let { accounts ->
                            { overlay.show(address, writeFromMenu(app, context, mail, accounts, address)) }
                        },
                    ) { app.contacts.email(address) }
                }
            }
            for (method in viaApps) {
                item(key = "m${method.dataId}") { MethodRow(app, contact, method, viaApps) }
            }
            for ((entry, info) in conversations) {
                item(key = "s${entry.key}|${info.id}") { ConversationRow(app, entry, info) }
            }
            item {
                GemRow(
                    if (app.prefs.isPinned(pin)) "unpin from home" else "pin to home",
                ) { app.prefs.togglePin(pin) }
            }
            item {
                GemRow("open contact card") { app.contacts.openCard(contact) }
            }
        }
    }
}

/**
 * The entries writing to [address] from [accounts], named with their apps: "write from" an
 * account where its app is told the sender, else "write in" the app, saying it picks the sender.
 * An entry whose app is gone stays, greyed, saying so.
 */
private fun writeFromMenu(app: GemApp, context: Context, mail: MailView, accounts: List<MailAccount>, address: String): List<MenuAction> =
    writeEntries(accounts, mail::label).map { (title, account) ->
        MenuAction(title, blocked = mail.missing(account)) { writeFrom(app, context, mail, account, address) }
    }
