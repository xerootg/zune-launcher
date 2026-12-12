package io.github.xerootg.gemstone.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import io.github.xerootg.gemstone.motion.GemMotion
import kotlinx.coroutines.launch

/** How thick the line along a hold button's foot is, in units. */
private const val HoldLine = 1f

/**
 * A confirmation for something that must not happen by accident, as a sheet (see [GemSheet]): on
 * it [title] (which names the thing, as "unlock front door?"), a [note], a box for a code when
 * [askCode], and at its foot a button labelled [holdLabel] whose label glows more and more while
 * it is pressed, then cancel. Only a hold that lasts [HOLD_MILLIS] of real time, with the finger
 * down throughout, calls [onConfirmed], once, with the code typed; letting go earlier, or sliding
 * off, lets the glow go and nothing happens. The clear area, cancel and back call [onCancel]. The
 * code lives only in this sheet's memory and goes with it.
 */
@Composable
fun GemHoldSheet(
    phase: OverlayPhase,
    progress: OverlayClock,
    title: String,
    holdLabel: String,
    note: String,
    askCode: Boolean,
    onConfirmed: (code: String?) -> Unit,
    onCancel: () -> Unit,
) {
    val open = phase != OverlayPhase.Closing
    BackHandler(enabled = open, onBack = onCancel)
    var code by remember { mutableStateOf("") }
    val ready = !askCode || code.isNotEmpty()
    GemSheet(
        title,
        phase,
        progress,
        onCancel,
        top = {
            SheetPrompt(title)
            Explain(if (ready) note else "type the code first", top = 4f)
            if (askCode) {
                // The box keeps its own 4 units clear above and below.
                GemTextBox(code, { code = it }, "code", kind = EntryKind.Secret, enabled = open)
                Spacer(Modifier.height(gemUnits(4f)))
            }
        },
        foot = {
            HoldButton(holdLabel, ready, open) { onConfirmed(code.takeIf { askCode }) }
            SheetButton("cancel", open, onCancel)
        },
    )
}

/**
 * The sheet button a hold confirms with. While it is pressed a glow copy of its label builds,
 * with a hairline along its foot, following the real time since the touch ([holdFill]); [onFilled]
 * is called once, only when [holdComplete] says the hold has lasted with the finger still down:
 * animation speed settings change nothing here. While the code is missing ([ready] false) its
 * label stands greyed and it takes no touch; once the sheet is closing ([open] false) it no
 * longer answers either. A screen reader names it as a button to press and hold; there is
 * deliberately no single action that completes it.
 */
@Composable
private fun HoldButton(label: String, ready: Boolean, open: Boolean, onFilled: () -> Unit) {
    val enabled = ready && open
    val palette = LocalPalette.current
    val fill = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val filled by rememberUpdatedState(onFilled)
    var fired by remember { mutableStateOf(false) }
    val line = gemUnits(HoldLine)
    SheetButtonFace(
        label,
        usable = ready,
        Modifier
            .drawBehind {
                val tall = line.toPx()
                drawRect(palette.accent, Offset(0f, size.height - tall), Size(size.width * fill.value, tall))
            }
            .semantics {
                role = Role.Button
                contentDescription = label
                stateDescription = if (ready) "press and hold for a second" else "type the code first"
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val holding = scope.launch {
                        while (!fired) {
                            // Once a frame, measured against the clock, never against an animation.
                            withFrameNanos { }
                            val elapsed = SystemClock.uptimeMillis() - down.uptimeMillis
                            fill.snapTo(holdFill(elapsed))
                            if (holdComplete(elapsed)) {
                                fired = true
                                filled()
                            }
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        // Also when the gesture itself is cancelled (the button turned off
                        // mid-hold): the clock stops, so it can never fire after.
                        if (!fired) {
                            holding.cancel()
                            scope.launch { fill.animateTo(0f, tween(GemMotion.frames(8), easing = LinearEasing)) }
                        }
                    }
                }
            },
        glow = { fill.value },
    )
}
