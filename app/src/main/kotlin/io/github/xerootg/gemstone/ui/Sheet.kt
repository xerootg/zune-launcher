package io.github.xerootg.gemstone.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import io.github.xerootg.gemstone.motion.GemMotion
import io.github.xerootg.gemstone.motion.Settle

// A sheet's places, in units: how far it rises into place and sinks back, its least height, how
// far down its prompt hangs, the soft shadow above its edge, a button's height and where its label
// hangs inside it.
internal const val SheetRise = 320f
internal const val SheetHeight = 321f
private const val SheetPromptTop = 6f
private const val SheetShadow = 24f
internal const val SheetButtonHeight = 64f
private const val SheetLabelTop = 38f

/**
 * A light panel rising from the foot of the screen over a clear area that cancels when tapped: a
 * thin accent line along its top and a soft shadow above that. [title] names it to screen readers,
 * which announce it as it opens; the clear area is not offered to them, as back and the sheet's
 * own cancel button do the same. [top] stands at its head; [foot] at its foot, the buttons. On it
 * the palette turns over: dark type on light, or light on dark. It rises into place while it
 * fades in, and closing sinks the whole rise while it fades out. While closing the clear area no
 * longer cancels and the head no longer scrolls, so a drag reaches the page.
 *
 * It is measured in the upright unit, so a turned phone does not blow it up past the screen. It
 * stands [SheetHeight] units tall, but never more than [SheetShare] of the room above the
 * keyboard, so some clear area to cancel with is always left; it grows past that only as far as
 * its buttons need. The buttons always stand at the foot of what shows, and when the room is too
 * short for everything only the head scrolls.
 */
@Composable
internal fun GemSheet(
    title: String,
    phase: OverlayPhase,
    progress: OverlayClock,
    onCancel: () -> Unit,
    top: @Composable ColumnScope.() -> Unit,
    foot: @Composable ColumnScope.() -> Unit,
) {
    val unit = uprightUnit()
    CompositionLocalProvider(LocalGemUnit provides unit) {
        ProvideGemType(unit) { SheetPanel(title, phase, progress, onCancel, top, foot) }
    }
}

// Of the room above the keyboard, the most a sheet takes before its head starts to scroll.
private const val SheetShare = 0.75f

@Composable
private fun SheetPanel(
    title: String,
    phase: OverlayPhase,
    progress: OverlayClock,
    onCancel: () -> Unit,
    top: @Composable ColumnScope.() -> Unit,
    foot: @Composable ColumnScope.() -> Unit,
) {
    val outer = LocalPalette.current
    val open = phase != OverlayPhase.Closing
    val rise = gemUnits(SheetRise)
    val shadow = gemUnits(SheetShadow)
    val buttons = gemUnits(2 * SheetButtonHeight)
    val cancel by rememberUpdatedState(onCancel)
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val tallest = maxOf(maxHeight * SheetShare, minOf(buttons, maxHeight))
        Box(Modifier.fillMaxSize().pointerInput(open) { if (open) detectTapGestures { cancel() } })
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .heightIn(max = tallest)
                .semantics { paneTitle = title }
                .graphicsLayer {
                    val e = progress.shown(Settle.Standard)
                    translationY = rise.toPx() * (1f - e)
                    alpha = e
                }
                .drawBehind {
                    // The soft shadow above the edge, darkest next to the panel.
                    val tall = shadow.toPx()
                    drawRect(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.47f)), startY = -tall, endY = 0f),
                        topLeft = Offset(0f, -tall),
                        size = size.copy(height = tall),
                    )
                }
                .lightPanel(outer)
                .swallowTaps()
                .navigationBarsPadding(),
        ) {
            CompositionLocalProvider(LocalPalette provides gemPalette(!outer.isDark, outer.accentOnText, outer.accent)) {
                Column(Modifier.fillMaxWidth().heightIn(min = minOf(gemUnits(SheetHeight), tallest)), verticalArrangement = Arrangement.SpaceBetween) {
                    // Measured after the foot, the head gets what is left and scrolls inside it.
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState(), enabled = open), content = top)
                    Column(content = foot)
                }
            }
        }
    }
}

/** A sheet's prompt: one plain line at its head, two if it must, in the panel's dark type. */
@Composable
internal fun SheetPrompt(text: String) {
    GemText(text, GemType.MenuTitle, Modifier.padding(horizontal = gemUnits(8f)).hangFrom(SheetPromptTop, GemType.MenuTitle), maxLines = 2)
}

/**
 * A button of a sheet: full width, [SheetButtonHeight] units tall, its label in the menu's entry
 * type hung near its foot, 8 in. At the touch the whole button dips to 0.2 and recovers over seven
 * frames. Once the sheet is closing ([open] false) it no longer answers.
 */
@Composable
fun SheetButton(label: String, open: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val dip = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (pressed) dip.snapTo(1f) else dip.animateTo(0f, tween(GemMotion.frames(7), easing = LinearEasing))
    }
    SheetButtonFace(
        label,
        usable = true,
        Modifier
            .graphicsLayer { alpha = 1f - 0.8f * dip.value }
            .clickable(source, indication = null, enabled = open, role = Role.Button, onClick = onClick),
    )
}

/**
 * The look every sheet button shares, whatever answers its touch. Not [usable], its label stands
 * at 0.4. [glow], 0..1, lights a glow copy of the label, for a button whose answer builds while
 * it is held.
 */
@Composable
internal fun SheetButtonFace(label: String, usable: Boolean, modifier: Modifier, glow: (() -> Float)? = null) {
    Box(Modifier.fillMaxWidth().height(gemUnits(SheetButtonHeight)).then(modifier)) {
        RowText(
            label,
            GemType.MenuEntry,
            LocalPalette.current.text.copy(alpha = if (usable) 1f else 0.4f),
            Modifier.padding(start = gemUnits(8f)).hangFrom(SheetLabelTop, GemType.MenuEntry),
            glow = glow,
        )
    }
}

/**
 * A yes-or-no question as a sheet: [prompt] at its head, a [note] under it where one is given,
 * and at its foot [confirm] above [cancel]. The clear area above, cancel and back call [onCancel];
 * [confirm] calls [onConfirm]. Either closes the sheet, which runs what was chosen as it goes.
 */
@Composable
fun GemConfirmSheet(
    prompt: String,
    confirm: String,
    cancel: String,
    phase: OverlayPhase,
    progress: OverlayClock,
    note: String? = null,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val open = phase != OverlayPhase.Closing
    GemSheet(
        prompt,
        phase,
        progress,
        onCancel,
        top = {
            SheetPrompt(prompt)
            if (note != null) Explain(note, top = 4f)
        },
        foot = {
            SheetButton(confirm, open, onConfirm)
            SheetButton(cancel, open, onCancel)
        },
    )
}

/**
 * Takes every tap on a panel, so a tap between its controls never reaches what lies beneath (the
 * clear area that cancels). Its controls still answer first. Unlike a click it offers nothing to
 * screen readers.
 */
internal fun Modifier.swallowTaps(): Modifier = pointerInput(Unit) { detectTapGestures { } }
