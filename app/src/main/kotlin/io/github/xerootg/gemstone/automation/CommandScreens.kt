package io.github.xerootg.gemstone.automation

import io.github.xerootg.gemstone.ui.Question
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.xerootg.gemstone.settings.SettingLink
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.apps.ShortcutState
import io.github.xerootg.gemstone.apps.shortcutBlockedLine
import io.github.xerootg.gemstone.automation.commands.Command
import io.github.xerootg.gemstone.automation.commands.CommandActions
import io.github.xerootg.gemstone.automation.commands.CommandForm
import io.github.xerootg.gemstone.automation.commands.LINK_PROVIDER
import io.github.xerootg.gemstone.automation.commands.LinkCommand
import io.github.xerootg.gemstone.automation.commands.PickedShortcut
import io.github.xerootg.gemstone.automation.commands.SHORTCUT_PROVIDER
import io.github.xerootg.gemstone.automation.commands.ShortcutCommand
import io.github.xerootg.gemstone.automation.commands.TASKER_PROVIDER
import io.github.xerootg.gemstone.automation.commands.Tasker
import io.github.xerootg.gemstone.automation.commands.TaskerStatus
import io.github.xerootg.gemstone.automation.commands.TaskerTask
import io.github.xerootg.gemstone.automation.commands.linkProblem
import io.github.xerootg.gemstone.automation.commands.shownLink
import io.github.xerootg.gemstone.automation.commands.taskerLine
import io.github.xerootg.gemstone.data.AppEntry
import io.github.xerootg.gemstone.settings.SettingRow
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What settings says about one kind of command: its add row, and what removing one loses. */
private class Words(val add: String, val addDetail: String, val lost: String)

private fun wordsOf(kind: String) = when (kind) {
    TASKER_PROVIDER -> Words("add a tasker task", "a task by its name in tasker, run when you tap it", "the task stays in tasker.")
    SHORTCUT_PROVIDER -> Words("add an app shortcut", "any shortcut an app offers, such as a saved session or a conversation", "the app keeps its shortcut.")
    else -> Words("add a link", "an address an app on this phone opens, such as the app's own link", "its address is lost.")
}

/** A command's line with whether it is guarded, for the page; settings says plain as well. */
private fun <T : Command> lineOf(kind: CommandActions<T>, command: T, plainToo: Boolean = false) =
    kind.line(command) + if (command.guarded) " · guarded" else if (plainToo) " · plain" else ""

/**
 * Looks again at what can be started each time the launcher comes to the front and whenever an
 * app changes its shortcuts, so a row follows what changed elsewhere (Tasker's settings, an app
 * dropping a shortcut, the home app). [always] looks even with none saved, for settings.
 */
@Composable
private fun LookWhileInFront(app: GemApp, kind: CommandActions<*>, always: Boolean = false) {
    val changed by app.shortcuts.changed.collectAsState()
    LifecycleResumeEffect(kind, changed) {
        app.automation.refreshLater(kind, always)
        onPauseOrDispose { }
    }
}

/**
 * One kind of command on the automation page, in the owner's order. A tap starts a plain one or
 * opens the confirmation for a guarded one; one that cannot be started now stays, greyed, with
 * the reason under it. Holding one offers pin to home and its form in settings.
 */
@Composable
fun <T : Command> CommandSection(app: GemApp, kind: CommandActions<T>, focus: String?, open: (Screen) -> Unit, onConfirm: (Confirmation) -> Unit) {
    val items = kind.store.items.collectAsState().value ?: return Status("loading", busy = true)
    val unreadable by kind.store.unreadable.collectAsState()
    // Passed to each row, so a row greys or comes back as soon as a look says so.
    val look by kind.look.collectAsState()
    LookWhileInFront(app, kind)
    // Only for the moment the section takes to go: what to do about it is in settings.
    if (unreadable) return Status(kind.unreadableLine)
    val focused = items.indexOfFirst { "${kind.id}:${it.id}" == focus }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = focused.coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
        items(items, key = { it.id }) { command ->
            val action = kind.action(command, look)
            val menu = listOf(pinEntry(app, action), settingsEntry(open, Screen.CommandForm(kind.id, command.id)))
            ActionRow(app, action, lineOf(kind, command), menu, onConfirm)
        }
    }
}

/**
 * One kind of command in settings, automation: each in the owner's order, a tap opening its form
 * (where plain or guarded is chosen too), holding one offering move and remove; then a row to add
 * one, greyed with the reason while none could be started (Tasker not installed, this launcher
 * not the home app). Tasker's part first says what to switch on, where something is missing.
 */
@Composable
fun <T : Command> CommandSettings(app: GemApp, kind: CommandActions<T>, open: (Screen, HeroOrigin?) -> Unit) {
    val items = kind.store.items.collectAsState().value
    val unreadable by kind.store.unreadable.collectAsState()
    val look by kind.look.collectAsState()
    val overlay = LocalOverlay.current
    val words = wordsOf(kind.id)
    LookWhileInFront(app, kind, always = true)
    if (kind.id == TASKER_PROVIDER) TaskerAccess(app, look?.all)
    val addBlocked = when (kind.id) {
        TASKER_PROVIDER -> look?.all?.takeIf { it == taskerLine(TaskerStatus.NotInstalled) }
        SHORTCUT_PROVIDER -> look?.all
        else -> null
    }
    when {
        items == null -> Status("reading the saved ${kind.title}", busy = true)
        unreadable -> UnreadableList(
            kind.unreadableLine,
            words.add,
            reload = { app.automation.change(kind.store) { reload() } },
            startOver = { app.automation.change(kind.store) { startOver() } },
            lost = "the saved ${kind.title} are lost.",
        )
        else -> {
            items.forEachIndexed { index, command ->
                val menu = moveEntries(index, items.size) { by -> app.automation.change(kind.store) { move(command.id, by) } } +
                    MenuAction("remove") {
                        overlay.ask(Question("remove ${command.name}?", "remove it", words.lost) { app.automation.remove(kind, command.id) })
                    }
                // Why it cannot be started, for one alone (a shortcut gone); a reason for the whole kind is said once above.
                val why = look?.each?.get(command.id)
                key(command.id) {
                    SettingLink(
                        command.name,
                        key = command.id,
                        detail = listOfNotNull(lineOf(kind, command, plainToo = true), why).joinToString(" · "),
                        onLongClick = { overlay.show(command.name, menu) },
                        holdLabel = "move or remove",
                    ) { open(Screen.CommandForm(kind.id, command.id), it) }
                }
            }
            // Tasker's reason is already said above, by what it needs.
            SettingLink(words.add, detail = words.addDetail, blocked = addBlocked, showReason = kind.id != TASKER_PROVIDER) {
                open(if (kind.id == SHORTCUT_PROVIDER) Screen.ShortcutPicker else Screen.CommandForm(kind.id, null), it)
            }
        }
    }
}

/**
 * What Tasker still needs before it takes a task, by the [line] of the latest look: nothing shown
 * once it is ready. The run-tasks permission is asked for here in one tap (or, once Android will
 * no longer ask, the tap opens this launcher's page in the phone's settings); switching Tasker on
 * and external access are Tasker's own, which a row opens.
 */
@Composable
private fun TaskerAccess(app: GemApp, line: String?) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Kept, and whether it counts as a refusal; see refusedOnce.
        app.prefs.noteAnswer(Tasker.PERMISSION, granted, activity?.shouldShowRequestPermissionRationale(Tasker.PERMISSION) == true)
        app.automation.refreshLater(app.automation.tasker, always = true)
    }
    var unopened by remember { mutableStateOf(false) }
    line ?: return
    when (line) {
        taskerLine(TaskerStatus.NoPermission) -> SettingRow("allow running tasker tasks", detail = "this launcher needs tasker's permission to run its tasks") {
            val permission = Tasker.PERMISSION
            if (!app.prefs.hasRefused(permission) || activity?.shouldShowRequestPermissionRationale(permission) == true) {
                ask.launch(permission)
            } else {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        taskerLine(TaskerStatus.Off) -> {
            Explain(line, top = 4f)
            SettingRow("open tasker", detail = if (unopened) "tasker would not open: open it from its icon" else null) {
                unopened = !openTasker(context, prefs = false)
            }
        }
        taskerLine(TaskerStatus.NoAccess) -> {
            Explain(line, top = 4f)
            SettingRow("open tasker's preferences", detail = if (unopened) "tasker would not open: open it from its icon" else null) {
                unopened = !openTasker(context, prefs = true)
            }
        }
        else -> Explain(line, top = 4f)
    }
}

/**
 * Opens the installed Tasker, on its preferences' misc tab when [prefs] (sent to that package
 * only, so no other app can take it), else or failing that at its start; false when neither opened.
 */
private fun openTasker(context: Context, prefs: Boolean): Boolean {
    val installed = Tasker.PACKAGES.firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null } ?: return false
    val tab = Intent(Tasker.ACTION_OPEN_PREFS).setPackage(installed).putExtra(Tasker.EXTRA_PREFS_TAB, Tasker.MISC_TAB)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).takeIf { prefs }
    val start = context.packageManager.getLaunchIntentForPackage(installed)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return listOfNotNull(tab, start).any { runCatching { context.startActivity(it) }.isSuccess }
}

/**
 * A kept list in settings while it cannot be read: one [line] saying so, the [add] row greyed,
 * and rows to read it again or, only on the owner's word, to start a new list in its place
 * ([lost] says what that loses). Nothing is written over the saved list before that.
 */
@Composable
fun UnreadableList(line: String, add: String, reload: () -> Unit, startOver: () -> Unit, lost: String) {
    val overlay = LocalOverlay.current
    Explain(line, top = 4f)
    SettingRow(add, blocked = "not until the saved ones are read again or dropped") {}
    SettingRow("read them again", onClick = reload)
    SettingRow("start a new list") {
        overlay.ask(Question("start a new list?", "start over", lost, onConfirm = startOver))
    }
}

/**
 * Every shortcut the apps offer now, each under its app's name; a tap carries it to the form that
 * names it. Read off the main thread; only the home app can read them, so otherwise it says so.
 */
@Composable
fun ShortcutPickerScreen(app: GemApp, open: (Screen) -> Unit) {
    val entries by app.apps.apps.collectAsState()
    val changed by app.shortcuts.changed.collectAsState()
    // Read again on each return, since the home app may have changed elsewhere meanwhile.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    // Null while reading, and also null inside when this launcher may not read them.
    val offered by produceState<Offered?>(null, entries, changed, resumes) {
        value = withContext(Dispatchers.IO) {
            Offered(
                app.shortcuts.available.takeIf { it }?.let {
                    entries.sortedBy { it.label.lowercase() }.flatMap { entry -> app.shortcuts.offered(entry).map { entry to it } }
                },
            )
        }
    }
    GemScreen("add an app shortcut") {
        val read = offered ?: return@GemScreen Status("loading", busy = true)
        val list = read.list ?: return@GemScreen Status(shortcutBlockedLine(ShortcutState.NotHome, null).orEmpty())
        if (list.isEmpty()) return@GemScreen Status("no app on this phone offers a shortcut")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            items(list, key = { (entry, info) -> "${entry.key}|${info.id}" }) { (entry, info) ->
                val label = info.shortLabel?.toString()?.takeIf { it.isNotBlank() } ?: info.id
                GemRow(label, detail = entry.label) {
                    open(Screen.CommandForm(SHORTCUT_PROVIDER, null, PickedShortcut(entry.key, entry.label, info.id, label)))
                }
            }
        }
    }
}

/** The shortcuts the apps offer, as read; [list] is null when this launcher may not read them. */
private class Offered(val list: List<Pair<AppEntry, ShortcutInfo>>?)

/** A command's form, by the provider id of its [kind]; see each form. [close] leaves once it is saved. */
@Composable
fun CommandFormScreen(app: GemApp, kind: String, id: String?, pick: PickedShortcut?, close: () -> Unit) {
    when (kind) {
        TASKER_PROVIDER -> TaskerForm(app, id, close)
        SHORTCUT_PROVIDER -> ShortcutForm(app, id, pick, close)
        LINK_PROVIDER -> LinkForm(app, id, close)
    }
}

/** Adding a Tasker task by its name when [id] is null, otherwise changing the saved one. */
@Composable
private fun TaskerForm(app: GemApp, id: String?, close: () -> Unit) {
    val kind = app.automation.tasker
    val existing = remember(id) { kind.store.items.value?.firstOrNull { it.id == id } }
    var task by remember { mutableStateOf(existing?.task.orEmpty()) }
    var guarded by remember { mutableStateOf(existing?.guarded ?: false) }
    CommandFormFrame(
        app, kind, existing?.name ?: "add a tasker task",
        about = "sends the task to tasker once each time you fire it",
        fields = listOf(
            { GemTextBox(task, { task = it }, "task name", kind = EntryKind.Label) },
            { Explain(if (task != task.trim()) CommandForm.EDGE_SPACE else "exactly as it is named in tasker: capitals, spaces and all", form = true) },
        ),
        typed = listOf(task, guarded),
        guarded = guarded, onGuarded = { guarded = it },
        missing = if (task.isBlank()) CommandForm.NO_TASK else null,
        adding = existing == null,
        made = { TaskerTask(existing?.id.orEmpty(), task, guarded) },
        close = close,
    )
}

/** Naming a picked shortcut when adding ([pick]), otherwise changing the saved one with [id]. */
@Composable
private fun ShortcutForm(app: GemApp, id: String?, pick: PickedShortcut?, close: () -> Unit) {
    val kind = app.automation.appShortcuts
    val existing = remember(id) { kind.store.items.value?.firstOrNull { it.id == id } }
    // Neither a pick nor a saved one (it was removed meanwhile): nothing to show.
    val base = existing ?: pick?.let { ShortcutCommand("", it.label, it.appKey, it.appName, it.shortcutId) } ?: return GemScreen("app shortcut") { Status(CommandActions.GONE) }
    var name by remember { mutableStateOf(base.name) }
    var guarded by remember { mutableStateOf(base.guarded) }
    CommandFormFrame(
        app, kind, existing?.name ?: "add an app shortcut",
        about = "starts one of ${base.appName}'s shortcuts each time you fire it",
        fields = listOf(
            { GemTextBox(name, { name = it }, "name", kind = EntryKind.Line) },
            { Explain(pick?.let { "${it.appName} calls it \"${it.label}\"" }.orEmpty(), form = true) },
        ),
        typed = listOf(name, guarded),
        guarded = guarded, onGuarded = { guarded = it },
        missing = if (name.isBlank()) CommandForm.NO_NAME else null,
        adding = existing == null,
        made = { base.copy(name = name.trim(), guarded = guarded) },
        close = close,
    )
}

/**
 * Adding a link when [id] is null, otherwise changing the saved one: a name and an address. The
 * address is kept only sealed and, once typed, the form shows how lists will show it.
 */
@Composable
private fun LinkForm(app: GemApp, id: String?, close: () -> Unit) {
    val kind = app.automation.links
    val existing = remember(id) { kind.store.items.value?.firstOrNull { it.id == id } }
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var address by remember { mutableStateOf(existing?.address.orEmpty()) }
    var guarded by remember { mutableStateOf(existing?.guarded ?: false) }
    val problem = linkProblem(name, address)
    CommandFormFrame(
        app, kind, existing?.name ?: "add a link",
        about = "opened with the app that handles it each time you fire it; kept sealed on this phone",
        fields = listOf(
            { GemTextBox(name, { name = it }, "name", kind = EntryKind.Line) },
            {
                // Two boxes in a row stand apart, as in the web hook form.
                Spacer(Modifier.height(gemUnits(8f)))
                GemTextBox(address, { address = it }, "address, such as https:// or an app's own", kind = EntryKind.PrivateAddress)
            },
            // Always present, so nothing below jumps as the address is typed.
            { Explain(if (problem == null) "listed as ${shownLink(address)}" else "", form = true) },
        ),
        typed = listOf(name, address, guarded),
        guarded = guarded, onGuarded = { guarded = it },
        missing = problem,
        adding = existing == null,
        made = { LinkCommand(existing?.id.orEmpty(), name.trim(), address.trim(), guarded) },
        close = close,
    )
}

/**
 * What every command's form shares: a line about it, its own [fields], plain or guarded, what
 * still keeps it from being saved ([missing]), and save. Saved only sealed, off the main thread
 * with the save button waiting meanwhile; what is typed lives only in this page's memory until then.
 * A failed save's line goes once anything [typed] changes.
 */
@Composable
private fun <T : Command> CommandFormFrame(
    app: GemApp,
    kind: CommandActions<T>,
    title: String,
    about: String,
    fields: List<@Composable () -> Unit>,
    typed: List<Any>,
    guarded: Boolean,
    onGuarded: (Boolean) -> Unit,
    missing: String?,
    adding: Boolean,
    made: () -> T,
    close: () -> Unit,
) {
    var problem by remember(typed) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    GemScreen(title) {
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            item(key = "about") { Explain(about, form = true) }
            fields.forEachIndexed { index, field -> item(key = "field$index") { field() } }
            item(key = "risk") { GuardedRow(guarded) { onGuarded(!guarded) } }
            item(key = "riskNote") {
                Explain("tap to change; guarded is for anything that should not fire by accident", form = true)
            }
            item(key = "status") { Explain(problem ?: missing.orEmpty(), form = true) }
            item(key = "go") {
                Spacer(Modifier.height(gemUnits(8f)))
                GemWideButton(GemIcon.Add, if (saving) busyLabel("saving") else "save", enabled = missing == null && !saving) {
                    saving = true
                    problem = null
                    scope.launch {
                        if (app.automation.save(kind, made(), adding)) close() else problem = CANNOT_SEAL
                        saving = false
                    }
                }
            }
        }
    }
}
