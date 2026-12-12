package io.github.xerootg.gemstone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import io.github.xerootg.gemstone.motion.Accel
import io.github.xerootg.gemstone.motion.Settle

/**
 * Where an alphabetical list's letters lead: the letters it offers ([present]), and [go], which
 * takes the list to one. The index down the list's edge and the letter picker both use it, so a
 * letter does the same from either.
 */
class LetterJump(val present: Set<String>, val go: (String) -> Unit)

/**
 * The jump for [list], scrolling with [scrollTo] to the row of a letter. While a paged list is
 * incomplete every letter is offered, since any may still be on its way; one not read yet is
 * handed to [onSeek] until it is settled (see [seekUntilSettled]), and the list scrolls there once
 * it arrives (see [landing]). A later letter, or the list leaving, stops waiting for the earlier one.
 */
@Composable
fun <T> rememberLetterJump(list: Lettered<T>, onSeek: (suspend (String) -> Seek)?, scrollTo: (Int) -> Unit): LetterJump {
    val seeking = onSeek != null && !list.complete
    val currentSeek by rememberUpdatedState(onSeek)
    // The picker holds on to the jump it was opened with; it still goes by the list as it is now.
    val current by rememberUpdatedState(list)
    val scroll by rememberUpdatedState(scrollTo)
    var wanted by remember { mutableStateOf<String?>(null) }
    // What the seek for [wanted] settled on; null while it is still reading.
    var found by remember { mutableStateOf<Seek?>(null) }
    LaunchedEffect(wanted) {
        val letter = wanted ?: return@LaunchedEffect
        val seek = currentSeek ?: return@LaunchedEffect
        val result = seekUntilSettled(letter, seek)
        // A letter chosen since may not have stopped this one yet; its answer is not for it.
        if (wanted == letter) found = result
    }
    LaunchedEffect(list, wanted, found) {
        val letter = wanted ?: return@LaunchedEffect
        val land = landing(letter, list, found) ?: return@LaunchedEffect
        land.letter?.let { scroll(list.rowOf(it)) }
        wanted = null
    }
    return LetterJump(if (seeking) AllLetters else list.letters) { letter ->
        val now = current
        if (letter in now.letters || currentSeek == null) {
            wanted = null
            now.rowOf(letter).takeIf { it >= 0 }?.let(scroll)
        } else {
            found = null
            wanted = letter
        }
    }
}

private val AllLetters = IndexLetters.map { it.toString() }.toSet()

/**
 * The marker heading a letter group of a list: a tap opens the letter picker for [jump]. It is
 * still heard as a heading, so a screen reader can move by the groups.
 */
@Composable
fun JumpMarker(letter: String, shape: MarkerShape, jump: LetterJump, modifier: Modifier = Modifier, unit: Dp = gemUnits(1f)) {
    val overlay = LocalOverlay.current
    LetterMarker(letter, shape, modifier.semantics { heading() }, unit, onClickLabel = "choose a letter") { overlay.pick(jump) }
}

// The letter picker's grid, in units: how far in from the left it starts, and the least room
// above its first row. Below a tall status bar, the grid starts that much clear of the bar instead.
private const val PickerLeft = 10f
private const val PickerTop = 24f
private const val PickerClear = 4f

// Where the word that closes the picker stands in its slot, in units.
private const val CloseLeft = 12f
private const val CloseTop = 22f

/** How far the grid rises on its way in, and rises again on its way out, in units. */
internal const val PickerRise = 100f

/** The share of the opening the grid holds still before it rises. */
private const val PickerWait = 3f / 15f

/** The grid's offset below its resting place, in units: up from below as it opens, on up past it as it closes. */
internal fun pickerGridOffset(arrival: Float, departure: Float): Float =
    PickerRise * (1f - gridArrived(arrival)) - PickerRise * Settle.Firm.transform(departure)

/** How opaque the grid is: fading in as it rises into place, out as it rises away. */
internal fun pickerGridAlpha(arrival: Float, departure: Float): Float = shownAt(gridArrival(arrival), departure, Settle.Firm)

private fun gridArrival(arrival: Float) = ((arrival - PickerWait) / (1f - PickerWait)).coerceIn(0f, 1f)

private fun gridArrived(arrival: Float) = Settle.Firm.transform(gridArrival(arrival))

/**
 * Letter picker: the list goes almost dark and a grid of letter tiles rises into place. The first
 * slot holds a small word that closes it, as tapping beside the tiles and the system's back do;
 * with it the grid is seven full rows of four. Tapping a lit letter calls [onPick]. Closing, the
 * grid keeps rising and fades while the dark lifts, slowly at first, so a list that jumps as the
 * picker closes jumps behind it.
 */
@Composable
internal fun JumpList(present: Set<String>, phase: OverlayPhase, progress: OverlayClock, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val palette = LocalPalette.current
    val open = phase != OverlayPhase.Closing
    val unit = gemUnits(1f)
    val density = LocalDensity.current
    val bar = with(density) { WindowInsets.statusBars.getTop(density).toDp() }
    // A fixed place from the top of the screen, unless the status bar reaches down into it.
    val top = maxOf(gemUnits(PickerTop), bar + gemUnits(PickerClear))
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = progress.shown(Settle.Hard, Accel.Hard)
                scaleX = ScrimOvershoot
                scaleY = ScrimOvershoot
            }
            .background(palette.background.copy(alpha = 0.92f))
            .clickable(remember { MutableInteractionSource() }, indication = null, enabled = open, onClick = onDismiss),
    )
    Column(
        Modifier
            .graphicsLayer {
                translationY = unit.toPx() * pickerGridOffset(progress.arrival(), progress.departure())
                alpha = pickerGridAlpha(progress.arrival(), progress.departure())
            }
            // On a short screen (a phone on its side) the grid is taller than the window, so it
            // scrolls while open and every letter can still be reached.
            .verticalScroll(rememberScrollState(), enabled = open)
            .padding(start = gemUnits(PickerLeft), top = top)
            .navigationBarsPadding(),
    ) {
        (listOf<String?>(null) + IndexLetters.map { it.toString() }).chunked(4).forEach { slots ->
            // Each tile's outline is smaller than its slot, which leaves the gaps between them.
            Row {
                for (letter in slots) {
                    if (letter == null) {
                        CloseWord(onDismiss.takeIf { open })
                    } else {
                        LetterMarker(letter, MarkerShape.Picker, active = letter in present, onClick = { onPick(letter) }.takeIf { open })
                    }
                }
            }
        }
    }
}

/** The picker's first slot: a small word in the heaviest weight that closes it, glowing while pressed. */
@Composable
private fun CloseWord(onDismiss: (() -> Unit)?) {
    val slot = gemUnits(MarkerShape.Picker.slotWidth)
    PressText(
        "back",
        GemType.Heading,
        LocalPalette.current.text,
        Modifier.padding(start = gemUnits(CloseLeft)).hangFrom(CloseTop, GemType.Heading),
        touch = Modifier.size(slot),
        onClick = onDismiss,
    )
}
