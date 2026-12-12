package io.github.xerootg.gemstone.automation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.automation.homeassistant.HA_PROVIDER
import io.github.xerootg.gemstone.automation.webhooks.HOOK_PROVIDER
import io.github.xerootg.gemstone.motion.HoldTiming
import io.github.xerootg.gemstone.settings.SettingPage
import io.github.xerootg.gemstone.ui.GemHoldSheet
import io.github.xerootg.gemstone.ui.GemOverlayHost
import io.github.xerootg.gemstone.ui.OverlayKind
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.rememberPivotState
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.Status

/**
 * The automation page: the actions the owner chose, ready to use, as a twist with one section
 * for each kind that has any, in the owner's order. Choosing and setting up are done in
 * settings; with nothing chosen yet the page holds one row that leads there. Opened at [focus]
 * (from a pin that does not fire by itself), it starts on that action's section with the action
 * in view.
 *
 * A guarded action's confirmation is drawn over the whole page; only a completed hold there
 * fires it, and it fires through the same firer as every other action. Leaving the launcher
 * cancels it. An action fired here that fails opens a menu saying why, with the ways on from
 * there (see [FailurePrompts]).
 */
@Composable
fun AutomationScreen(app: GemApp, focus: String?, open: (Screen) -> Unit) {
    val updates by app.automation.updates.collectAsState()
    val haStatus by app.automation.homeAssistantStatus.collectAsState()
    // Read again on the status too: the server's arrival reaches the status and the updates by
    // separate ways, and whichever comes first, the sections are then read with the server there.
    val sections = remember(updates, haStatus, focus) { app.automation.sections(focus) }
    var confirming by remember { mutableStateOf<Confirmation?>(null) }
    val onConfirm: (Confirmation) -> Unit = { confirming = it }
    // A confirmation is never left waiting on screen for when the phone comes out again.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { confirming = null }
    FailurePrompts(app, onConfirm)
    Box(Modifier.fillMaxSize()) {
        GemScreen("automation", contentTop = 65f) {
            HoldTiming {
                // While a saved server is still being made, or a kept list still being opened (just
                // after the launcher starts), its sections are not known yet; waiting for them keeps the twist from starting
                // without them and then starting over, swipe and all, when they arrive.
                if (haStatus == Automation.HaStatus.BUILDING || app.automation.listsLoading()) return@HoldTiming Status("loading", busy = true)
                if (sections.isEmpty()) return@HoldTiming NothingChosen(app, haStatus, updates, open)
                // A fresh twist when the sections change, so it starts on the right one.
                key(sections) {
                    val pivot = rememberPivotState(app.automation.sectionIndex(focus, sections)) { sections.size }
                    GemPivot(sections.map { it.title }, pivot = pivot) { page ->
                        SectionPage(app, sections[page], focus, open, onConfirm)
                    }
                }
            }
        }
        GemOverlayHost(confirming, OverlayKind.Sheet) { confirm, phase, progress ->
            val action = confirm.action
            // A fresh sheet for each confirmation, so a code typed for one door is never there for another.
            key(confirm) {
                GemHoldSheet(
                    phase,
                    progress,
                    title = "${action.verb} ${action.name.lowercase()}?",
                    holdLabel = "hold to ${action.verb}",
                    note = "press and hold for a second; letting go sooner does nothing",
                    askCode = action.needsCode,
                    onConfirmed = { code ->
                        confirming = null
                        app.automation.firer.fire(afterHold(confirm, code))
                    },
                    onCancel = { confirming = null },
                )
            }
        }
    }
}

/**
 * The page with nothing to show: one row to settings, automation, where the choosing is done, with
 * a line saying why it is empty ([updates] follows the kept lists and the choices it reads).
 */
@Composable
private fun NothingChosen(app: GemApp, haStatus: Automation.HaStatus, updates: List<Any?>, open: (Screen) -> Unit) {
    val line = remember(haStatus, updates) {
        nothingShownLine(app.automation.unreadableList(), haStatus.cannotUse, app.automation.signedOutWithChoices())
    }
    GemRow("choose what shows here", detail = line) { open(Screen.Setting(SettingPage.Automation)) }
}

/**
 * Opens a menu when an action fired from this page fails, so the failure cannot pass unseen and
 * the next step is one tap away. The menu is titled with the action's name; its first entry, not
 * one to tap, is what was tried and why it failed, on as many lines as that takes. Then: try it
 * again, through the same rule as a tap on its row (a guarded one opens its confirmation again;
 * nothing is ever sent again by itself), and for Home Assistant, open its own app instead. Where
 * the action has turned into another since (an unlock that may have arrived, the lock now
 * reading unlocked), that entry is named by what a tap does now, not as trying again; and while
 * the menu is open it follows the lock, so an entry greyed while the lock was moving becomes
 * usable once it settles. Only firings made while the page is open ask: one from home says its
 * result on its pin's hold menu.
 */
@Composable
private fun FailurePrompts(app: GemApp, onConfirm: (Confirmation) -> Unit) {
    val overlay = LocalOverlay.current
    val firer = app.automation.firer
    // Firings started before the page opened are not asked about; after that each failure is
    // asked about once, by its own number, since firings can end in any order.
    val opened = remember { firer.latest }
    val asked = remember { HashSet<Long>() }
    val feedback by firer.feedback.collectAsState()
    // The failure whose menu was opened last, and that menu's other entries, to follow it.
    var shown by remember { mutableStateOf<Shown?>(null) }
    LaunchedEffect(feedback) {
        val failures = feedback.values.filter { it.failed && it.firing > opened && it.firing !in asked && it.action != null }
        val failed = failures.maxByOrNull { it.firing } ?: return@LaunchedEffect
        val fired = failed.action ?: return@LaunchedEffect
        // Off the main thread: whether the app is there is a package lookup.
        val haApp = if (fired.provider == HA_PROVIDER) withContext(Dispatchers.IO) { haAppEntry(app) } else null
        val why = MenuAction("tried to ${fired.verb}", blocked = failed.line, info = true) {}
        val menu = Shown(fired, why, haApp)
        overlay.show(fired.name, menu.entries(app, firer, onConfirm))
        // Marked only once shown, so a change of feedback meanwhile (another row's "sending…")
        // cannot lose the menu. Several at once (rare): the latest asks, and the others say why
        // on their own rows.
        asked += failures.map { it.firing }
        shown = menu
    }
    // While that menu is open, its try-again entry follows the server's view of the lock.
    LaunchedEffect(shown) {
        val menu = shown ?: return@LaunchedEffect
        val ha = app.automation.homeAssistant.value?.takeIf { menu.fired.provider == HA_PROVIDER } ?: return@LaunchedEffect
        var current = overlay.actions
        combine(ha.view, ha.moving) { _, _ -> }
            .takeWhile { overlay.actions === current }
            .collect {
                val entries = menu.entries(app, firer, onConfirm)
                current = entries
                overlay.update(entries)
            }
    }
}

/** A failure's menu: the action that failed, the line saying why, and Home Assistant's app where it applies. */
private class Shown(val fired: AutomationAction, val why: MenuAction, val haApp: MenuAction?) {
    /** The menu's entries, with try-again decided from the action as it stands now. */
    fun entries(app: GemApp, firer: ActionFirer, onConfirm: (Confirmation) -> Unit): List<MenuAction> {
        val now = app.automation.current(fired)
        val label = if (now.verb == fired.verb) "try again: ${now.verb}" else now.verb
        // Decided again when chosen, from the action as it stands then. One that has to wait by
        // then, or has turned into another action than the entry names, does nothing: the entry
        // never does what it does not say, and the row says where things stand.
        val again = MenuAction(label, blocked = (tap(now) as? Tap.Wait)?.line, live = true) {
            val then = app.automation.current(fired)
            if (then.verb != now.verb) return@MenuAction
            when (val decided = tap(then)) {
                is Tap.Fire -> firer.fire(decided.request)
                is Confirmation -> onConfirm(decided)
                is Tap.Wait -> Unit
            }
        }
        return listOfNotNull(why, again, haApp)
    }
}

/**
 * One section's rows. Home Assistant, the web hooks and the commands have pages of their own; any other
 * source is shown through the generic section, so a new kind needs nothing here.
 */
@Composable
private fun SectionPage(app: GemApp, section: Section, focus: String?, open: (Screen) -> Unit, onConfirm: (Confirmation) -> Unit) {
    when (section.source) {
        HA_PROVIDER -> HaPage(app, section.title, focus, open, onConfirm)
        HOOK_PROVIDER -> WebHookSection(app, focus, open, onConfirm)
        in app.automation.commands.map { it.id } -> CommandSection(app, app.automation.commands.first { it.id == section.source }, focus, open, onConfirm)
        else -> app.automation.sources.firstOrNull { it.id == section.source }?.let { GenericSection(app, it, focus, open, onConfirm) }
    }
}
