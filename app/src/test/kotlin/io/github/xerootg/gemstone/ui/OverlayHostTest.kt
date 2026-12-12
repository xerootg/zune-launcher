package io.github.xerootg.gemstone.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.xerootg.gemstone.TestRecomposer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * The overlay host: what it keeps drawn while an overlay closes, where touches go then, and when
 * what was chosen runs. Then the menu as built on it: its panel reaches the foot of the screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayHostTest {
    @get:Rule
    val screen = TestRecomposer()

    // Runs [millis] of frames, then lets what changed in the last of them reach the screen: state
    // written by an animation is seen at the next frame.
    private fun idle(millis: Long) {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(34))
    }

    private fun tap(controller: ActivityController<ComponentActivity>, x: Float, y: Float) {
        val view = controller.get().window.decorView
        val now = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0))
        idle(20)
    }

    @Test
    fun aClosingOverlayStaysDrawnLetsTouchesThroughAndThenGoes() {
        val value = mutableStateOf<String?>(null)
        val phases = ArrayList<OverlayPhase>()
        var page = 0
        var overlay = 0
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent(screen.recomposer) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { page++ })
                    GemOverlayHost(value.value, OverlayKind.Menu) { _, phase, _ ->
                        if (phases.lastOrNull() != phase) phases += phase
                        // A scrim that takes every touch while the overlay is open.
                        Box(
                            Modifier.fillMaxSize().clickable(
                                remember { MutableInteractionSource() },
                                indication = null,
                                enabled = phase != OverlayPhase.Closing,
                            ) { overlay++ },
                        )
                    }
                }
            }
            idle(100)
            val view = controller.get().window.decorView
            val x = view.width / 2f
            val y = view.height / 2f
            value.value = "open"
            idle(500)
            tap(controller, x, y)
            assertEquals("the open overlay takes the tap", 1 to 0, overlay to page)
            value.value = null
            idle(16)
            tap(controller, x, y)
            assertEquals("the closing overlay lets the tap through", 1 to 1, overlay to page)
            assertEquals(OverlayPhase.Closing, phases.last())
            idle(500)
            val seen = phases.size
            tap(controller, x, y)
            assertEquals(1 to 2, overlay to page)
            assertEquals("nothing is composed once closed", seen, phases.size)
            assertEquals(listOf(OverlayPhase.Opening, OverlayPhase.Open, OverlayPhase.Closing), phases)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aChosenEntryRunsAsTheMenuStartsToClose() {
        val state = OverlayState()
        var ran = 0
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent(screen.recomposer) {
                CompositionLocalProvider(LocalPalette provides gemPalette(true, GemAccents[0].second)) {
                    ProvideGemType(gemUnits(1f)) {
                        Box(Modifier.fillMaxSize().background(Color.Black)) { GemOverlays(state) }
                    }
                }
            }
            idle(100)
            state.show("title", listOf(MenuAction("entry") { ran++ }))
            idle(500)
            val view = controller.get().window.decorView
            // The first entry, under the title, near the top of the panel.
            val unit = view.width / 272f
            tap(controller, view.width / 2f, (MenuTop + 36f + 24f) * unit)
            assertEquals("ran at the first frame of the close", 1, ran)
            assertEquals(null, state.actions)
            // The same place again, before the close is over, does not run it again.
            tap(controller, view.width / 2f, (MenuTop + 36f + 24f) * unit)
            assertEquals(1, ran)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theMenuPanelReachesTheFootOfTheScreen() {
        val state = OverlayState()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent(screen.recomposer) {
                CompositionLocalProvider(LocalPalette provides gemPalette(true, GemAccents[0].second)) {
                    ProvideGemType(gemUnits(1f)) {
                        Box(Modifier.fillMaxSize().background(Color.Black)) { GemOverlays(state) }
                    }
                }
            }
            idle(100)
            state.show("title", listOf(MenuAction("entry") {}))
            idle(500)
            val view = controller.get().window.decorView
            val picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(picture))
            // One entry, and still the light panel near the foot, not the dimmed page.
            val foot = picture.getPixel(view.width / 2, view.height - (view.height / 20))
            assertTrue("the foot is ${Integer.toHexString(foot)}", AndroidColor.red(foot) > 150)
            // Above the panel's resting line the page shows, dimmed.
            val above = picture.getPixel(view.width / 2, (view.width / 272f * (MenuTop - 20f)).toInt())
            assertTrue("above is ${Integer.toHexString(above)}", AndroidColor.red(above) < 60)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun launcher(state: OverlayState, page: @androidx.compose.runtime.Composable () -> Unit = {}): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent(screen.recomposer) {
            CompositionLocalProvider(LocalPalette provides gemPalette(true, GemAccents[0].second), LocalOverlay provides state) {
                ProvideGemType(gemUnits(1f)) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        page()
                        GemOverlays(state)
                    }
                }
            }
        }
        idle(100)
        return controller
    }

    @Test
    fun aListsMarkerOpensThePickerWithTheListsLetters() {
        val state = OverlayState()
        val list = lettered(listOf("abba", "air", "beck", "cher"), { it }) { it }
        val controller = launcher(state) { LetteredList(list) { GemRow(it) {} } }
        try {
            val view = controller.get().window.decorView
            val unit = view.width / 272f
            // The first marker: the list's first row, its square 8 in.
            tap(controller, 30f * unit, 30f * unit)
            assertEquals(setOf("A", "B", "C"), state.picking?.present)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aConfirmedQuestionRunsOnceAsTheSheetCloses() {
        val state = OverlayState()
        var ran = 0
        val controller = launcher(state)
        try {
            state.ask(Question("sure?", "do it") { ran++ })
            idle(800)
            val view = controller.get().window.decorView
            val unit = view.width / 272f
            // The confirm button stands above cancel, the two of them at the sheet's foot.
            val confirmY = view.height - 1.5f * SheetButtonHeight * unit
            tap(controller, view.width / 2f, confirmY)
            assertEquals(1, ran)
            assertEquals(null, state.question)
            tap(controller, view.width / 2f, confirmY)
            assertEquals("a tap during the close does nothing", 1, ran)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cancelLeavesThingsAsTheyAre() {
        val state = OverlayState()
        var ran = 0
        val controller = launcher(state)
        try {
            state.ask(Question("sure?", "do it") { ran++ })
            idle(800)
            val view = controller.get().window.decorView
            tap(controller, view.width / 2f, view.height - 0.5f * SheetButtonHeight * view.width / 272f)
            assertEquals(0, ran)
            assertEquals(null, state.question)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aCompletedHoldConfirmsOnceAndTheSheetCloses() {
        val asking = mutableStateOf<String?>(null)
        var confirmed = 0
        var cancelled = 0
        val controller = launcher(OverlayState()) {
            GemOverlayHost(asking.value, OverlayKind.Sheet) { _, phase, progress ->
                GemHoldSheet(phase, progress, "unlock door?", "hold to unlock", "press and hold", askCode = false, onConfirmed = {
                    asking.value = null
                    confirmed++
                }, onCancel = {
                    asking.value = null
                    cancelled++
                })
            }
        }
        try {
            asking.value = "door"
            idle(800)
            val view = controller.get().window.decorView
            val y = view.height - 1.5f * SheetButtonHeight * view.width / 272f
            val now = SystemClock.uptimeMillis()
            view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, view.width / 2f, y, 0))
            // Let go too soon: nothing.
            idle(400)
            view.dispatchTouchEvent(MotionEvent.obtain(now, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, view.width / 2f, y, 0))
            idle(200)
            assertEquals(0, confirmed)
            val again = SystemClock.uptimeMillis()
            view.dispatchTouchEvent(MotionEvent.obtain(again, again, MotionEvent.ACTION_DOWN, view.width / 2f, y, 0))
            idle(HOLD_MILLIS + 200)
            view.dispatchTouchEvent(MotionEvent.obtain(again, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, view.width / 2f, y, 0))
            idle(600)
            assertEquals(1 to 0, confirmed to cancelled)
            assertEquals(null, asking.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun backClosesTheOpenOverlayBeforeTheScreenHearsIt() {
        val state = OverlayState()
        var screenBacks = 0
        // The screen's handler is registered first, as the launcher's root one is.
        val controller = launcher(state) { BackHandler { screenBacks++ } }
        try {
            val back = controller.get().onBackPressedDispatcher
            state.show("title", listOf(MenuAction("entry") {}))
            idle(500)
            back.onBackPressed()
            idle(500)
            assertEquals("back closes the menu", null to 0, state.actions to screenBacks)
            back.onBackPressed()
            idle(100)
            assertEquals("the next back reaches the screen", 1, screenBacks)
            state.ask(Question("sure?", "do it") {})
            idle(800)
            back.onBackPressed()
            idle(800)
            assertEquals("back cancels the question", null to 1, state.question to screenBacks)
            back.onBackPressed()
            idle(100)
            assertEquals(2, screenBacks)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aTapOnTheEmptyPanelKeepsTheMenuOpen() {
        val state = OverlayState()
        val controller = launcher(state)
        try {
            state.show("title", listOf(MenuAction("entry") {}))
            idle(500)
            val view = controller.get().window.decorView
            tap(controller, view.width / 2f, view.height - view.height / 20f)
            assertEquals(1, state.actions?.size)
            // The dimmed page above the panel still closes it.
            tap(controller, view.width / 2f, view.width / 272f * (MenuTop - 20f))
            assertEquals(null, state.actions)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun noEntryAnswersWhileThePanelUnrolls() {
        val state = OverlayState()
        var ran = 0
        val controller = launcher(state)
        try {
            state.show("title", listOf(MenuAction("entry") { ran++ }))
            idle(16)
            val view = controller.get().window.decorView
            val unit = view.width / 272f
            tap(controller, view.width / 2f, (MenuTop + 36f + 24f) * unit)
            assertEquals(0, ran)
            assertEquals(1, state.actions?.size)
            idle(500)
            tap(controller, view.width / 2f, (MenuTop + 36f + 24f) * unit)
            assertEquals("open, it answers", 1, ran)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun aTurnedPhonesQuestionIsCancelledByItsButtonAtTheFoot() {
        val state = OverlayState()
        var ran = 0
        val controller = launcher(state)
        try {
            state.ask(Question("sure?", "do it") { ran++ })
            idle(800)
            val view = controller.get().window.decorView
            val unit = minOf(view.width, view.height) / 272f
            tap(controller, view.width / 2f, view.height - 0.5f * SheetButtonHeight * unit)
            assertEquals(0 to null, ran to state.question)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun aTurnedPhonesQuestionLeavesAClearAreaThatCancels() {
        val state = OverlayState()
        var ran = 0
        val controller = launcher(state)
        try {
            state.ask(Question("sure?", "do it") { ran++ })
            idle(800)
            val view = controller.get().window.decorView
            tap(controller, view.width / 2f, view.height / 10f)
            assertEquals(0 to null, ran to state.question)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theClosingMenuPanelAndScrimLetTouchesThrough() {
        val state = OverlayState()
        var page = 0
        val controller = launcher(state) { Box(Modifier.fillMaxSize().clickable { page++ }) }
        try {
            state.show("title", listOf(MenuAction("entry") {}))
            idle(500)
            val view = controller.get().window.decorView
            val scrimY = view.width / 272f * (MenuTop - 20f)
            tap(controller, view.width / 2f, scrimY)
            assertEquals("the open scrim closes the menu", null to 0, state.actions to page)
            tap(controller, view.width / 2f, view.height * 0.7f)
            assertEquals("the leaving panel lets the tap through", 1, page)
            tap(controller, view.width / 2f, scrimY)
            assertEquals("the leaving scrim lets the tap through", 2, page)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theClosingSheetPanelLetsTouchesThrough() {
        val state = OverlayState()
        var page = 0
        val controller = launcher(state) { Box(Modifier.fillMaxSize().clickable { page++ }) }
        try {
            state.ask(Question("sure?", "do it") {})
            idle(800)
            val view = controller.get().window.decorView
            val unit = view.width / 272f
            tap(controller, view.width / 2f, view.height - 0.5f * SheetButtonHeight * unit)
            assertEquals(null to 0, state.question to page)
            // The sheet's head, between its prompt and its buttons.
            tap(controller, view.width / 2f, view.height - 3f * SheetButtonHeight * unit)
            assertEquals(1, page)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun anOpenSheetIsAnnouncedByItsPrompt() {
        val state = OverlayState()
        val controller = launcher(state)
        try {
            state.ask(Question("sign out of this server?", "sign out") {})
            idle(800)
            val nodes = semantics(controller)
            assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "sign out of this server?" })
            // Only the sheet's own cancel button is offered as "cancel", not the clear area too.
            val cancels = nodes.filter { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("cancel") ||
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "cancel" }
            }
            assertEquals(1, cancels.size)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theHoldSheetIsAnnouncedByItsTitle() {
        val asking = mutableStateOf<String?>(null)
        val controller = launcher(OverlayState()) {
            GemOverlayHost(asking.value, OverlayKind.Sheet) { _, phase, progress ->
                GemHoldSheet(phase, progress, "unlock door?", "hold to unlock", "press and hold", askCode = false, onConfirmed = {}, onCancel = {})
            }
        }
        try {
            asking.value = "door"
            idle(800)
            assertTrue(semantics(controller).any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "unlock door?" })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Every node of the composition's semantics, merged as a screen reader reads them.
    private fun semantics(controller: ActivityController<ComponentActivity>): List<SemanticsNode> {
        fun find(view: View): ViewRootForTest? =
            view as? ViewRootForTest ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return walk(find(controller.get().window.decorView)!!.semanticsOwner.rootSemanticsNode)
    }
}
