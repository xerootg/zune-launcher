package io.github.xerootg.gemstone.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A fixed layout [width] by [height] units, fitted inside the system bars. Most screens scroll
 * and only need the 272-unit width, but a fixed one (now playing) would run off a short or
 * turned screen, and the video controls are laid out on a turned canvas 480 units wide. Here
 * the unit shrinks until the whole canvas fits, the canvas stands at [alignment], and type is
 * sized from the same unit (see [TypeRule]) so text still fits the boxes drawn for it.
 *
 * The unit is never larger than the phone's narrow side over 272, which is what a unit is on an
 * upright phone, so a turned phone does not count its long side and grow everything.
 *
 * A screen taller than the canvas leaves height over. With [fillHeight] the canvas takes all of
 * it and tells its content how many units that is ([GemCanvasScope.spareHeight]), for the
 * screen to share out its own way; otherwise the canvas keeps its height and the rest is empty.
 * The unit is never made smaller to use the room: it stays bound by the width, so a tall phone
 * shows the same sizes as any other. [fillWidth] does the same across: a turned phone wider than
 * the canvas gives it the width over ([GemCanvasScope.spareWidth]) at the same unit.
 */
@Composable
fun GemCanvas(
    height: Float,
    modifier: Modifier = Modifier,
    width: Float = 272f,
    alignment: Alignment = Alignment.TopCenter,
    fillHeight: Boolean = false,
    fillWidth: Boolean = false,
    content: @Composable GemCanvasScope.() -> Unit,
) {
    val uprightUnit = uprightUnit()
    BoxWithConstraints(modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = alignment) {
        val unit = minOf(maxWidth / width, maxHeight / height, uprightUnit)
        val spare = if (fillHeight) (maxHeight / unit - height).coerceAtLeast(0f) else 0f
        val across = if (fillWidth) (maxWidth / unit - width).coerceAtLeast(0f) else 0f
        CompositionLocalProvider(LocalGemUnit provides unit) {
            ProvideGemType(unit) {
                Box(Modifier.size(unit * (width + across), unit * (height + spare))) { CanvasScope(this, spare, across).content() }
            }
        }
    }
}

/** What a fitted canvas's content can know besides its box: the units of height it has spare. */
interface GemCanvasScope : BoxScope {
    /** Units of height beyond the canvas's own, when it was asked to fill the height; else 0. */
    val spareHeight: Float

    /** Units of width beyond the canvas's own, when it was asked to fill the width; else 0. */
    val spareWidth: Float
}

private class CanvasScope(box: BoxScope, override val spareHeight: Float, override val spareWidth: Float) : GemCanvasScope, BoxScope by box

/** A unit as it is on the phone held upright: its narrow side over 272, however it is turned. */
@Composable
fun uprightUnit(): Dp = LocalConfiguration.current.let { minOf(it.screenWidthDp, it.screenHeightDp).dp / 272f }
