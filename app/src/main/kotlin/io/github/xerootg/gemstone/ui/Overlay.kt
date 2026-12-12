package io.github.xerootg.gemstone.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.IntSize
import io.github.xerootg.gemstone.motion.GemMotion
import io.github.xerootg.gemstone.motion.unreachable

/*
 * The life of an overlay over the page: it opens, stands open, and closes. Closing is a phase of
 * its own, so a menu, the letter picker or a sheet can leave as visibly as it came. Whatever was
 * chosen runs at the start of the close, behind the leaving overlay, and from that moment the
 * overlay takes no more touches: they reach the page under it.
 */

enum class OverlayPhase { Opening, Open, Closing }

/** How long one kind of overlay takes to open and to close, in frames. */
class OverlayKind(val openFrames: Int, val closeFrames: Int) {
    companion object {
        /** A context menu closes as its opening in reverse, a little quicker. */
        val Menu = OverlayKind(15, 14)

        /** The letter picker leaves upward, quicker than it came. */
        val Picker = OverlayKind(15, 12)

        /** A sheet rising from the foot, and sinking back. */
        val Sheet = OverlayKind(30, 19)
    }
}

/**
 * One overlay's clock. It runs forward, in a straight line, over the kind's opening, and on a
 * close runs back down from wherever it stood, always over the kind's full closing time, so a
 * close begun early in the opening takes as long as any other. Each part of the overlay eases it in its own way: [arrival] is how far the opening
 * got, held where it stood once the close begins, and [departure] how far the close has gone.
 */
@Stable
class OverlayClock(private val kind: OverlayKind) {
    private val time = Animatable(0f)

    // Where the clock stood when the close began, so the close is measured from there.
    private var from by mutableFloatStateOf(0f)

    var phase by mutableStateOf(OverlayPhase.Opening)
        private set

    /** 0..1 in a straight line over the opening; held once closing starts. */
    fun arrival(): Float = if (phase == OverlayPhase.Closing) from else time.value

    /** 0..1 in a straight line over the close; 0 until it starts. */
    fun departure(): Float = when {
        phase != OverlayPhase.Closing -> 0f
        from <= 0f -> 1f
        else -> 1f - time.value / from
    }

    /**
     * How fully a part stands in place, 0 to 1: it arrives by [open] and leaves by [close], each
     * a curve over its own share of the time. A close begun mid-opening leaves from where the
     * part had got to, so nothing jumps.
     */
    fun shown(open: Easing, close: Easing = open): Float = shownAt(arrival(), departure(), open, close)

    suspend fun open() {
        phase = OverlayPhase.Opening
        time.animateTo(1f, tween(GemMotion.frames(kind.openFrames), easing = LinearEasing))
        phase = OverlayPhase.Open
    }

    suspend fun close() {
        from = time.value
        phase = OverlayPhase.Closing
        time.animateTo(0f, tween(GemMotion.frames(kind.closeFrames), easing = LinearEasing))
    }
}

/** [OverlayClock.shown] for a given [arrival] and [departure]. */
fun shownAt(arrival: Float, departure: Float, open: Easing, close: Easing = open): Float =
    open.transform(arrival.coerceIn(0f, 1f)) * (1f - close.transform(departure.coerceIn(0f, 1f)))

/**
 * Hosts one overlay of [kind] while [value] is set. Setting it opens the overlay; clearing it
 * closes it, and the overlay stays drawn with the last value until its close has run. Setting it
 * again before then opens it again from where it stood. [content] is told the phase and given the
 * clock to move by; while closing it is out of reach of the keyboard and screen readers, and
 * every touch passes through it to what lies beneath, so its own controls must also stop acting
 * then (they are handed the phase for that). What the overlay was closed for runs where [value]
 * is cleared, at the start of the close: see [OverlayState.close].
 */
@Composable
fun <T : Any> GemOverlayHost(value: T?, kind: OverlayKind, content: @Composable (value: T, phase: OverlayPhase, progress: OverlayClock) -> Unit) {
    val kept = remember { Kept<T>() }
    if (value != null) kept.value = value
    val shown = kept.value ?: return
    val open = value != null
    val clock = remember { OverlayClock(kind) }
    var closed by remember { mutableStateOf(false) }
    LaunchedEffect(open) {
        if (open) {
            closed = false
            clock.open()
        } else {
            clock.close()
            closed = true
        }
    }
    if (!open && closed) {
        kept.value = null
        return
    }
    // Read from [value], not the clock, so the overlay stops acting in the same frame it is closed.
    val phase = when {
        !open -> OverlayPhase.Closing
        clock.phase == OverlayPhase.Open -> OverlayPhase.Open
        else -> OverlayPhase.Opening
    }
    Box(Modifier.fillMaxSize().then(if (open) Modifier else Modifier.unreachable().then(PassThrough))) {
        content(shown, phase, clock)
    }
}

// The last value an overlay was shown with, kept for its close. Not state: it changes only along
// with the value or the clock, each of which already recomposes the host.
private class Kept<T> {
    var value: T? = null
}

/**
 * Lets every touch through to the siblings beneath: the overlay is still hit where it is drawn,
 * but it no longer stops the page under it from being hit too.
 */
private data object PassThrough : ModifierNodeElement<PassThroughNode>() {
    override fun create() = PassThroughNode()

    override fun update(node: PassThroughNode) = Unit
}

private class PassThroughNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) = Unit

    override fun onCancelPointerInput() = Unit

    override fun sharePointerInputWithSiblings() = true
}

/** A yes-or-no question asked in a sheet: [confirm] does it, [cancel] leaves things as they are. */
class Question(
    val prompt: String,
    val confirm: String,
    val note: String? = null,
    val cancel: String = "cancel",
    val onConfirm: () -> Unit,
)

/**
 * The overlays over the whole launcher, one at a time: a context menu of actions for the
 * long-pressed thing, the letter picker of an alphabetical list, or a yes-or-no question.
 */
class OverlayState {
    var title by mutableStateOf("")
        private set

    /** The open menu's entries; null while no menu is open, including while one closes. */
    var actions by mutableStateOf<List<MenuAction>?>(null)
        private set

    // Goes up with every menu shown, so a menu changed in place keeps its panel; see [update].
    var opened by mutableIntStateOf(0)
        private set

    /** The letters the open letter picker offers, and where each leads. */
    var picking by mutableStateOf<LetterJump?>(null)
        private set

    /** The question being asked. */
    var question by mutableStateOf<Question?>(null)
        private set

    val isOpen: Boolean get() = actions != null || picking != null || question != null

    fun show(title: String, actions: List<MenuAction>) {
        picking = null
        question = null
        this.title = title
        this.actions = actions
        opened++
    }

    /**
     * Changes the open menu's entries in place: the panel stays without arriving again, and each
     * entry keeps its place, so a [MenuAction.live] reason reads as changed rather than new.
     * Does nothing when no menu is open.
     */
    fun update(actions: List<MenuAction>) {
        if (this.actions != null) this.actions = actions
    }

    /** Opens the letter picker for [jump]. */
    fun pick(jump: LetterJump) {
        actions = null
        question = null
        picking = jump
    }

    /** Asks [question] in a sheet. */
    fun ask(question: Question) {
        actions = null
        picking = null
        this.question = question
    }

    /**
     * Closes the open overlay and then does [then], at once, while the overlay leaves. With none
     * open nothing happens, so a second tap that lands before the close shows does not act twice.
     * Returns whether one was open.
     */
    fun close(then: () -> Unit = {}): Boolean {
        if (!isOpen) return false
        actions = null
        picking = null
        question = null
        then()
        return true
    }
}

val LocalOverlay = staticCompositionLocalOf { OverlayState() }

/**
 * How much larger than the screen a dimming scrim is drawn. It turns with the screen as a card,
 * and at the full turn the far edge draws up to about 3% nearer the middle; a screen-sized scrim
 * would leave a strip of undimmed content there.
 */
const val ScrimOvershoot = 1.1f

/**
 * The launcher's overlays, drawn over every screen. Back closes the open one before anything on
 * the screen under it hears back: the handler is made afresh each time one opens, so it is the
 * newest.
 */
@Composable
fun GemOverlays(state: OverlayState) {
    if (state.isOpen) BackHandler { state.close() }
    // A menu opened from another one's entry arrives afresh in its place; one updated stays.
    key(state.opened) {
        GemOverlayHost(state.actions?.let { MenuShown(state.title, it) }, OverlayKind.Menu) { menu, phase, progress ->
            MenuPanel(menu.title, menu.actions, phase, progress, state::close)
        }
    }
    GemOverlayHost(state.picking, OverlayKind.Picker) { jump, phase, progress ->
        JumpList(jump.present, phase, progress, onDismiss = { state.close() }) { letter -> state.close { jump.go(letter) } }
    }
    GemOverlayHost(state.question, OverlayKind.Sheet) { question, phase, progress ->
        GemConfirmSheet(question.prompt, question.confirm, question.cancel, phase, progress, question.note, onCancel = { state.close() }) {
            state.close(question.onConfirm)
        }
    }
}

private class MenuShown(val title: String, val actions: List<MenuAction>)
