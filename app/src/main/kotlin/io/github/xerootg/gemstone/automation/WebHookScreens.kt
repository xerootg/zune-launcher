package io.github.xerootg.gemstone.automation

import io.github.xerootg.gemstone.ui.Question
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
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
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.automation.webhooks.WebHook
import io.github.xerootg.gemstone.automation.webhooks.WebHookStore
import io.github.xerootg.gemstone.automation.webhooks.formProblem
import io.github.xerootg.gemstone.automation.webhooks.hookIsPlain
import io.github.xerootg.gemstone.automation.webhooks.shownAddress
import io.github.xerootg.gemstone.automation.webhooks.webHookActionId
import io.github.xerootg.gemstone.motion.LocalFinish
import io.github.xerootg.gemstone.ui.EntryKind
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.GemIcon
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.GemTextBox
import io.github.xerootg.gemstone.ui.GemWideButton
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.Explain
import io.github.xerootg.gemstone.ui.Status
import io.github.xerootg.gemstone.ui.busyLabel
import kotlinx.coroutines.launch

/**
 * The owner's web hooks in their order, ready to use. A tap sends a plain hook, or opens the
 * confirmation for a guarded one; the row then says how it went. Each shows its address with
 * everything after the host hidden. Holding one offers pin to home and its form in settings.
 */
@Composable
fun WebHookSection(app: GemApp, focus: String?, open: (Screen) -> Unit, onConfirm: (Confirmation) -> Unit) {
    val hooks = app.automation.hooks.hooks.collectAsState().value ?: return Status("loading", busy = true)
    val unreadable by app.automation.hooks.unreadable.collectAsState()
    // Only for the moment the section takes to go: what to do about it is in settings.
    if (unreadable) return Status(WebHookStore.UNREADABLE)
    val focused = hooks.indexOfFirst { webHookActionId(it.id) == focus }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = focused.coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
        items(hooks, key = { it.id }) { hook ->
            val action = hook.action
            val menu = listOf(pinEntry(app, action), settingsEntry(open, Screen.WebHookForm(hook.id)))
            ActionRow(app, action, hookLine(hook), menu, onConfirm)
        }
    }
}

/** A hook's line: its address with everything after the host hidden, and whether it is guarded. */
private fun hookLine(hook: WebHook) = shownAddress(hook.address) + if (hook.guarded) " · guarded" else ""

/**
 * The web hooks in settings, automation: each in the owner's order, a tap opening its form (where
 * plain or guarded is chosen too), holding one offering move and remove; then a row to add one.
 */
@Composable
fun WebHookSettings(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    val hooks = app.automation.hooks.hooks.collectAsState().value
    val unreadable by app.automation.hooks.unreadable.collectAsState()
    val overlay = LocalOverlay.current
    when {
        hooks == null -> Status("reading the saved web hooks", busy = true)
        unreadable -> UnreadableList(
            WebHookStore.UNREADABLE,
            "add a web hook",
            reload = { app.automation.change { reload() } },
            startOver = { app.automation.change { startOver() } },
            lost = "the saved web hooks are lost.",
        )
        else -> {
            hooks.forEachIndexed { index, hook ->
                val menu = moveEntries(index, hooks.size) { by -> app.automation.change { move(hook.id, by) } } +
                    // Asked once more, since a removed hook's address and headers cannot be had back.
                    MenuAction("remove") {
                        overlay.ask(Question("remove ${hook.name}?", "remove it", "its address, headers and body are lost.") { app.automation.remove(hook.id) })
                    }
                key(hook.id) {
                    SettingLink(hook.name, key = hook.id, detail = shownAddress(hook.address) + if (hook.guarded) " · guarded" else " · plain", onLongClick = { overlay.show(hook.name, menu) }, holdLabel = "move or remove") {
                        open(Screen.WebHookForm(hook.id), it)
                    }
                }
            }
            SettingLink("add a web hook", detail = "a request to an address of your own, sent when you tap it") { open(Screen.WebHookForm(null), it) }
        }
    }
}

/**
 * Adding a web hook when [id] is null, otherwise changing the saved one: a name, the address, GET
 * or POST, a body for POST, extra headers one per line, and whether it is guarded. Saved only
 * sealed, off the main thread with the save button waiting meanwhile; what is typed lives only
 * in this page's memory until then. The body and headers are typed literally: nothing is
 * capitalised, corrected or offered to the keyboard's learning.
 */
@Composable
fun WebHookFormScreen(app: GemApp, id: String?) {
    val existing = remember(id) { app.automation.hooks.hooks.value?.firstOrNull { it.id == id } }
    val finish = LocalFinish.current
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var address by remember { mutableStateOf(existing?.address.orEmpty()) }
    var post by remember { mutableStateOf(existing?.method == WebHook.POST) }
    var body by remember { mutableStateOf(existing?.body.orEmpty()) }
    var headers by remember { mutableStateOf(existing?.headers.orEmpty()) }
    var guarded by remember { mutableStateOf(existing?.guarded ?: false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val missing = formProblem(name, address, headers)

    GemScreen(existing?.name ?: "add a web hook") {
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            item(key = "about") {
                Explain("sent once each time you fire it, exactly as written here; kept sealed on this phone", form = true)
            }
            item(key = "name") {
                GemTextBox(name, { name = it; problem = null }, "name", kind = EntryKind.Line)
            }
            item(key = "gap") { Spacer(Modifier.height(gemUnits(8f))) }
            item(key = "address") {
                GemTextBox(address, { address = it; problem = null }, "address, http:// or https://", kind = EntryKind.Address)
            }
            item(key = "plain") {
                // Always present, so the boxes below do not jump as the address is typed.
                Explain(if (hookIsPlain(address)) "not https: the request, headers and body cross the network unencrypted" else "", form = true)
            }
            item(key = "method") {
                GemRow(
                    if (post) "post" else "get",
                    detail = if (post) "sends the body below; tap for get" else "sends no body; tap for post",
                ) { post = !post }
            }
            item(key = "body") {
                GemTextBox(body, { body = it; problem = null }, "body", minLines = 3, kind = EntryKind.Literal)
            }
            item(key = "bodyNote") {
                Explain(if (post) "json is sent as json, anything else as plain text, unless a header says otherwise" else "a get sends no body: this is kept, but sent only with post", form = true)
            }
            item(key = "headers") {
                GemTextBox(headers, { headers = it; problem = null }, "extra headers, one per line: name: value", minLines = 2, kind = EntryKind.Literal)
            }
            item(key = "risk") { GuardedRow(guarded) { guarded = !guarded } }
            item(key = "riskNote") {
                Explain("tap to change; guarded is for anything that should not fire by accident", form = true)
            }
            item(key = "status") {
                Explain(problem ?: missing.orEmpty(), form = true)
            }
            item(key = "go") {
                Spacer(Modifier.height(gemUnits(8f)))
                GemWideButton(GemIcon.Add, if (saving) busyLabel("saving") else "save", enabled = missing == null && !saving) {
                    val hook = WebHook(
                        id = existing?.id.orEmpty(),
                        name = name.trim(),
                        address = address.trim(),
                        method = if (post) WebHook.POST else WebHook.GET,
                        body = body,
                        headers = headers,
                        guarded = guarded,
                    )
                    saving = true
                    scope.launch {
                        if (app.automation.save(hook, adding = existing == null)) finish() else problem = CANNOT_SEAL
                        saving = false
                    }
                }
            }
        }
    }
}

const val CANNOT_SEAL = "this phone could not store it safely: try again"
