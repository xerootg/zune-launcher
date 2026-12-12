package io.github.xerootg.gemstone.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.semantics.Role
import kotlin.math.pow

/**
 * Timing for every transition, in the launcher's own terms: durations are counted in frames at
 * 60 per second, distances in units of a canvas 272 wide, and depth is a push away from or
 * toward the viewer, drawn as a scale about the centre of the screen.
 */
object GemMotion {
    private const val Frame = 1000f / 60f

    fun frames(count: Int): Int = (count * Frame).toInt()

    /** Going forward, the leaving and the arriving screen both take this long. */
    val Forward = frames(29)

    /** Going back, likewise. */
    val Back = frames(19)

    /** Home waits for the header word to land, then fades up. */
    val HomeFadeIn = frames(14)

    val HomeSwitch = frames(30)
    val Overlay = frames(15)

    /** Now playing takes longer than an ordinary page, both ways. */
    val NowPlayingForward = frames(34)
    val NowPlayingBack = frames(24)

    /** Moving between sections of a twist page: the old one slides off as the new one slides in (see [SectionMoves]). */
    val SectionChange = frames(14)

    /** A part of a list folding away under its heading, or opening out again. */
    val Fold = frames(15)

    /** A row held this long lights up as selected; held to [HoldMenu] it opens its menu. */
    val HoldSelect = frames(28)
    val HoldMenu = frames(59)

    /**
     * The giant header is the page's back button: held this long it lights to full, and let go
     * it dims back over [HeaderSettle] frames, evenly.
     */
    val HeaderHold = frames(18)
    const val HeaderSettle = 15

    /** A held letter marker lights up after this long. */
    val MarkerHold = frames(23)

    /** Rows of people and messages answer sooner: selected at 18 frames, menu at 49. */
    val SocialHoldSelect = frames(18)
    val SocialHoldMenu = frames(49)

    /** The messaging page arrives more slowly than other pages. */
    val SocialForward = frames(39)

    /** Viewing distance: something pushed back by z draws at ViewingDistance / (ViewingDistance + z). */
    const val ViewingDistance = 1000f

    fun depthScale(z: Float): Float = ViewingDistance / (ViewingDistance + z)
}

/** Fast start, long settle. [strength] runs 0..100; the device uses 50 to 60 almost everywhere. */
class Settle(strength: Int) : Easing {
    private val power = 1f + strength / 40f

    override fun transform(fraction: Float): Float = 1f - (1f - fraction.coerceIn(0f, 1f)).pow(power)

    /** The share of the time at which the curve reaches [value]: the inverse of [transform]. */
    fun inverse(value: Float): Float = 1f - (1f - value.coerceIn(0f, 1f)).pow(1f / power)

    companion object {
        val Soft = Settle(50)
        val Standard = Settle(60)
        val Firm = Settle(80)
        val Hard = Settle(100)
    }
}

/** Slow start, fast finish: the mirror of [Settle], for fades that hold back before they go. */
class Accel(strength: Int) : Easing {
    private val power = 1f + strength / 40f

    override fun transform(fraction: Float): Float = fraction.coerceIn(0f, 1f).pow(power)

    companion object {
        val Firm = Accel(80)
        val Hard = Accel(100)
    }
}

/** [count] canvas units in pixels on a screen [screenWidthPx] wide (the canvas is 272 units wide). */
fun canvasPx(count: Float, screenWidthPx: Float): Float = count * screenWidthPx / 272f

/** [count] canvas units in pixels for the layer being drawn. */
fun GraphicsLayerScope.units(count: Float, screenWidthPx: Float): Float = canvasPx(count, screenWidthPx)

enum class Phase { Idle, EnterForward, ExitForward, EnterBack, ExitBack }

/**
 * Where a hero started: the tapped word that becomes the next screen's giant header, and the
 * tapped picture that becomes its header picture. Either may be missing. With no word the header
 * grows from its default place, a small word low at the left edge; with no picture the header
 * picture fades in where it rests. [key] names the tapped word, which stays hidden while the
 * header stands in for it.
 */
data class HeroOrigin(val key: String, val bounds: Rect?, val picture: Rect? = null)

/**
 * What a screen needs to animate itself. [progress] runs 0..1 over this screen's own part of
 * the transition. [hero] is set on the screen whose header flies and [heroProgress] times that
 * flight; [hiddenHeroKey] is set on the screen that owns the tapped word, which stays hidden
 * while the header stands in for it.
 */
class TransitionScope(
    val phase: Phase,
    val progress: () -> Float,
    val hero: HeroOrigin? = null,
    val hiddenHeroKey: String? = null,
    val heroProgress: () -> Float = progress,
    val screenWidthPx: Float = 1080f,
    val screenHeightPx: Float = 1920f,
    /** How long this screen's own part of the transition lasts, so parts can time themselves in frames. */
    val phaseMillis: Int = GemMotion.Forward,
    /**
     * This screen is on its way out. Usually the phase says so too, but during a page flip
     * the parts are told to hold still, and a screen may still need to know it is going.
     */
    val departing: Boolean = false,
    /**
     * The whole transition's clock, 0..1, and how long it runs. They differ from this screen's
     * own [progress] and [phaseMillis] only on a return that keeps the screen hidden at first.
     */
    val runProgress: () -> Float = progress,
    val runMillis: Int = phaseMillis,
    /** On a return that fades up late, this screen's own part has not started yet. */
    val waiting: () -> Boolean = { false },
)

val LocalTransition = compositionLocalOf { TransitionScope(Phase.Idle, { 1f }) }

/**
 * The system's "remove animations" is on. Motion the launcher runs for itself on a fixed clock,
 * which that setting does not slow, such as a long line scrolling sideways, stays still then.
 */
val LocalAnimationsRemoved = compositionLocalOf { false }

/**
 * Tap and long-press with the launcher's press response: a highlight lights up behind the element
 * while it is held and fades when released. No ripple, no movement. [role] tells a screen reader
 * what kind of control it is, where that is not plain from the element itself.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.gemPress(
    enabled: Boolean = true,
    highlight: Color = Color.Unspecified,
    role: Role? = null,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val glow = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (pressed) glow.snapTo(1f) else glow.animateTo(0f, tween(GemMotion.frames(8), easing = LinearEasing))
    }
    this
        .drawBehind {
            if (highlight != Color.Unspecified && glow.value > 0f) drawRect(highlight, alpha = 0.16f * glow.value)
        }
        .combinedClickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            role = role,
            onLongClickLabel = onLongClickLabel,
            onLongClick = onLongClick,
            onClick = onClick,
        )
}
