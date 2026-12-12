package io.github.xerootg.gemstone.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.TextStyle
import io.github.xerootg.gemstone.motion.GemMotion

/** What a box is for, which decides its keyboard and whether it shows what is typed. */
enum class EntryKind(val options: KeyboardOptions, val oneLine: Boolean) {
    /** Words to someone: sentences, several lines. */
    Prose(KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Default), oneLine = false),

    /** A web address: its own keyboard, nothing corrected or capitalised. */
    Address(KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next), oneLine = true),

    /**
     * An address that can carry a token, such as an app's own link: one line, nothing corrected,
     * and a password-class keyboard so nothing typed is suggested or learned. Shown as typed.
     */
    PrivateAddress(KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Next), oneLine = true),

    /** A user name, typed as it is. */
    Name(KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next), oneLine = true),

    /** A short line of ordinary words, such as a place's name. */
    Line(KeyboardOptions(imeAction = ImeAction.Next), oneLine = true),

    /**
     * Where a place is, a street address or coordinates, kept as typed so nothing is corrected.
     * It ends its form, so the keyboard's key closes the keyboard.
     */
    Location(KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), oneLine = true),

    /** A name kept exactly as typed, in any script, such as a Wi-Fi network's: nothing corrected. */
    Exact(KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next), oneLine = true),

    /** A name in words, such as an app's: one line, typed as it is in any script. */
    Label(KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), oneLine = true),

    /** Words to look for: one line, and the keyboard's search key acts on them. */
    Search(KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search), oneLine = true),

    /**
     * Text sent exactly as typed, such as a request body or headers: several lines, nothing
     * capitalised or corrected, and a password-class keyboard so nothing typed is suggested or
     * learned, since it can carry a token. Shown as typed.
     */
    Literal(
        KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Default),
        oneLine = false,
    ),

    /** A password or key: shown as dots, kept out of the keyboard's suggestions, and never glowing. */
    Secret(KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), oneLine = true),
}

/**
 * A box to type into: a box in the text colour at 0.4 with barely rounded corners, inset
 * [inset] units from each side, with the text 8 units inside it in [style]. The prompt is in the
 * full text colour, as what is typed will be. The box keeps 4 units clear above and below it, so
 * a one-line box takes a 44-unit slot and two boxes in a row stand 8 apart. At the touch it
 * brightens and what is typed gains a soft glow; both settle back over eight frames. Prose and
 * literal text wrap onto as many lines as they need, and the enter key starts a new line: it
 * never acts on what was typed, so nothing is sent by a stray press of enter. The other [kind]s
 * are one line, for a form; a [EntryKind.Search] box hands what was typed to [onSearch] when the
 * keyboard's search key is pressed. Not [enabled], it looks the same but takes no touch, focus or
 * typing, for a box on something that is leaving.
 */
@Composable
fun GemTextBox(
    value: String,
    onValueChange: (String) -> Unit,
    prompt: String,
    modifier: Modifier = Modifier,
    minLines: Int = 3,
    kind: EntryKind = EntryKind.Prose,
    inset: Float = 8f,
    style: TextStyle = GemType.Entry,
    onSearch: () -> Unit = {},
    readOnly: Boolean = false,
    enabled: Boolean = true,
) {
    val lines = if (kind.oneLine) 1 else minLines
    val secret = kind == EntryKind.Secret
    val palette = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val glow = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (pressed) glow.snapTo(1f) else glow.animateTo(0f, tween(GemMotion.frames(8), easing = LinearEasing))
    }
    val lit by remember { derivedStateOf { glow.value > 0f } }
    // The field takes the plain ramp style: it lays its text out at the density the app provides,
    // whose sp already follow the canvas. Only text drawn directly (the prompt, the glow copy)
    // takes the correction, so all three come out the same size.
    val shown = style.copy(color = palette.text)
    val corner = gemUnits(BoxCorner)
    val padding = gemUnits(8f)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        readOnly = readOnly,
        enabled = enabled,
        textStyle = shown.forField(),
        cursorBrush = SolidColor(palette.accent),
        minLines = lines,
        singleLine = kind.oneLine,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = kind.options,
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        interactionSource = source,
        modifier = modifier.fillMaxWidth().padding(horizontal = gemUnits(inset), vertical = gemUnits(BoxClear)),
        decorationBox = { field ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        drawRoundRect(
                            palette.text.copy(alpha = 0.4f + 0.4f * glow.value),
                            cornerRadius = CornerRadius(corner.toPx()),
                        )
                    }
                    .padding(padding),
            ) {
                if (value.isEmpty()) GemText(prompt, style, maxLines = lines)
                // A blurred copy of the text under the field, faded while drawing so a press does
                // not recompose the box; it lines up because it has the same style and width.
                if (lit && value.isNotEmpty() && !secret) {
                    BasicText(
                        value,
                        Modifier.fillMaxWidth().graphicsLayer { alpha = glow.value },
                        shown.copy(shadow = Shadow(palette.text.copy(alpha = 0.8f), blurRadius = 24f)).onCanvas(),
                        softWrap = !kind.oneLine,
                        maxLines = if (kind.oneLine) 1 else Int.MAX_VALUE,
                    )
                }
                field()
            }
        },
    )
}

// The box's corner radius, and the room it keeps clear above and below itself, in units.
private const val BoxCorner = 3f
private const val BoxClear = 4f

/** A faint line across the page, 256 units long, 2 thick and 8 in, feathered at both ends. */
@Composable
fun Hairline(modifier: Modifier = Modifier) {
    val color = LocalPalette.current.text
    Canvas(modifier.padding(start = gemUnits(8f)).width(gemUnits(256f)).height(gemUnits(2f))) {
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, color.copy(alpha = 0.4f), color.copy(alpha = 0.4f), Color.Transparent)))
    }
}
