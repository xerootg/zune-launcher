package io.github.xerootg.gemstone.chats

import io.github.xerootg.gemstone.ui.Question
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.xerootg.gemstone.settings.SettingLink
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.automation.CANNOT_SEAL
import io.github.xerootg.gemstone.automation.UnreadableList
import io.github.xerootg.gemstone.automation.moveEntries
import io.github.xerootg.gemstone.contacts.entryOf
import io.github.xerootg.gemstone.motion.LocalEntryKeep
import io.github.xerootg.gemstone.motion.LocalInFront
import io.github.xerootg.gemstone.ui.EntryKind
import io.github.xerootg.gemstone.ui.GemIcon
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.Status
import io.github.xerootg.gemstone.ui.busyLabel
import io.github.xerootg.gemstone.ui.GemTextBox
import io.github.xerootg.gemstone.ui.GemWideButton
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.gemUnits
import kotlinx.coroutines.launch
import java.util.UUID

/** The words of the row that adds a link, wherever it stands, and the line under it. */
const val ADD = "add a conversation link"
const val ADD_DETAIL = "paste a discord, signal, telegram or whatsapp conversation's link and name it"

/** What a form says of a link removed while it was open. */
const val GONE = "this link is no longer saved"

/**
 * Settings, conversations: every saved conversation link in the owner's order, a tap opening its
 * form, holding one offering move and remove; then the row to add one. A list that cannot be read
 * says so and writes nothing over it until the owner chooses to read it again or start anew.
 */
@Composable
fun ChatLinkSettings(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val links by app.chatLinks.store.items.collectAsState()
    val unreadable by app.chatLinks.store.unreadable.collectAsState()
    val overlay = LocalOverlay.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { app.chatLinks.load() }
    Explain("a conversation pinned by its link opens straight into that chat or channel in its app. links are kept sealed on this phone.")
    val list = links
    when {
        list == null -> Status("reading the saved conversation links", busy = true)
        unreadable -> UnreadableList(
            ChatLinks.UNREADABLE,
            ADD,
            reload = { scope.launch { app.chatLinks.reload() } },
            startOver = { scope.launch { app.chatLinks.startOver() } },
            lost = "the saved conversation links are lost.",
        )
        else -> {
            list.forEachIndexed { index, link ->
                val menu = moveEntries(index, list.size) { by -> scope.launch { app.chatLinks.move(link.id, by) } } +
                    MenuAction("remove") {
                        overlay.ask(Question("remove ${link.name}?", "remove it", LinkLost) { app.chatLinks.remove(link.id) })
                    }
                key(link.id) {
                    SettingLink(
                        link.name,
                        key = link.id,
                        detail = link.target?.let { "${it.app.id} · ${it.kind}" } ?: NOT_READ,
                        onLongClick = { overlay.show(link.name, menu) },
                        holdLabel = "move or remove",
                    ) { open(Screen.ChatLinkForm(link.id), it) }
                }
            }
            SettingLink(ADD, detail = ADD_DETAIL) { open(Screen.ChatLinkForm(null), it) }
        }
    }
}

/**
 * Adding a conversation link when [id] is null, otherwise changing the saved one: a name, which
 * is required, and the link, read as it is typed to say which app will open it or why it is not
 * one. [shared] is a link handed over from another app's share sheet to start from; [sharedText]
 * is set when something was shared that held none. [pkg] is the chat app's package for a form
 * opened from that app: it shapes the box's prompt, and a link of that app is kept with it, so it
 * opens there. A new link is pinned to home as it is saved; an edited one renames its pin. The
 * save runs in the store, keyed by this form's draft, so it finishes with its pin whatever covers
 * or closes the page, and saving the draft again changes that link rather than adding another;
 * the page only waits for it. Kept only sealed, saved off the main thread; what is typed lives
 * only in this page's memory until then, typed on a keyboard that learns nothing from the link.
 */
@Composable
fun ChatLinkFormScreen(app: GemApp, id: String?, shared: String, sharedText: Boolean, pkg: String?, close: () -> Unit) {
    val links by app.chatLinks.store.items.collectAsState()
    val unreadable by app.chatLinks.store.unreadable.collectAsState()
    LaunchedEffect(Unit) { app.chatLinks.load() }
    val title = if (id == null) ADD else "conversation link"
    val list = links ?: return GemScreen(title) { Status("loading", busy = true) }
    if (unreadable) return GemScreen(title) { Status(ChatLinks.UNREADABLE) }
    val existing = remember(id) { list.firstOrNull { it.id == id } }
    if (id != null && existing == null) return GemScreen(title) { Status(GONE) }
    ChatLinkForm(app, existing, shared, sharedText, pkg, close)
}

@Composable
private fun ChatLinkForm(app: GemApp, existing: ChatLink?, shared: String, sharedText: Boolean, pkg: String?, close: () -> Unit) {
    val apps by app.apps.apps.collectAsState()
    val hinted = pkg?.let(ChatApp::byPackage)
    // Kept with the page's place on the back stack, so a share opening another form over this one
    // leaves what was typed here when the owner comes back; never in saved state, as the link is private.
    val keep = LocalEntryKeep.current
    var name by keep.keep("chat-link-name", listOf(existing?.id)) { mutableStateOf(existing?.name.orEmpty()) }
    var address by keep.keep("chat-link-address", listOf(existing?.id)) { mutableStateOf(existing?.address ?: shared) }
    // This form's draft, which its saves are kept by; with the page, so a save outlives it.
    val draft = keep.keep("chat-link-draft", listOf(existing?.id)) { mutableStateOf(UUID.randomUUID().toString()) }.value
    var failed by remember(name, address) { mutableStateOf<String?>(null) }
    // The draft's save, running or done, found again when the page comes back over one.
    val inFront = LocalInFront.current
    var job by remember(draft) { mutableStateOf(app.chatLinks.saving(draft)) }
    var saving by remember(job) { mutableStateOf(job?.isCompleted == false) }
    LaunchedEffect(job) {
        val running = job ?: return@LaunchedEffect
        val result = running.await()
        saving = false
        when (result) {
            ChatLinkSave.NotSealed -> failed = CANNOT_SEAL
            ChatLinkSave.Gone -> failed = GONE
            // Only while this form is the one in front: an equal form shared over it must not be closed by it.
            is ChatLinkSave.Kept -> if (inFront()) close()
        }
    }
    val target = readChatLink(address).target
    val missing = chatLinkProblem(name, address)
    val installed = target?.app?.packages?.any { entryOf(apps, it) != null } == true
    // Always present, so nothing below jumps as the link is typed.
    val opens = when {
        target == null && sharedText && address.isEmpty() -> "the shared text holds no conversation link: paste one here"
        target == null -> ""
        installed -> "opens in ${target.app.id}: a ${target.kind}"
        else -> "a ${target.app.id} ${target.kind}, but ${target.app.id} is not installed: its pin stays greyed until it is"
    }
    GemScreen(existing?.name ?: ADD) {
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            item(key = "about") { Explain("opens straight into the conversation in its app; kept sealed on this phone", form = true) }
            item(key = "name") { GemTextBox(name, { name = it }, "name", kind = EntryKind.Line) }
            item(key = "link") {
                // Two boxes in a row stand apart, as in the other forms.
                Spacer(Modifier.height(gemUnits(8f)))
                GemTextBox(address, { address = it }, promptFor(hinted), kind = EntryKind.PrivateAddress)
            }
            item(key = "opens") { Explain(opens, form = true) }
            item(key = "status") { Explain(failed ?: missing.orEmpty(), form = true) }
            item(key = "go") {
                Spacer(Modifier.height(gemUnits(8f)))
                GemWideButton(GemIcon.Add, if (saving) busyLabel("saving") else "save", enabled = missing == null && target != null && !saving) {
                    val read = target ?: return@GemWideButton
                    // The app it was added from, or kept from before while it is still that app's link.
                    val from = pkg?.takeIf { hinted == read.app } ?: existing?.pkg?.takeIf { existing.app == read.app.id }
                    val made = ChatLink(existing?.id.orEmpty(), name.trim(), read.app.id, read.address, from)
                    job = app.chatLinks.save(draft, made, adding = existing == null)
                }
            }
        }
    }
}

/** What the link box asks for: an example of [hinted]'s links for a form opened from that app. */
private fun promptFor(hinted: ChatApp?) = when (hinted) {
    ChatApp.Discord -> "link, such as https://discord.com/channels/…"
    ChatApp.Signal -> "link, such as https://signal.me/#p/…"
    ChatApp.Telegram -> "link, such as https://t.me/…"
    ChatApp.WhatsApp -> "link, such as https://wa.me/…"
    null -> "conversation link"
}
