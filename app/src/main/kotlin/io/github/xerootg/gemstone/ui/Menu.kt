package io.github.xerootg.gemstone.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.xerootg.gemstone.motion.GemMotion
import io.github.xerootg.gemstone.motion.Settle

/**
 * One entry of a context menu. [blocked] says why it cannot be used, and how to make it usable.
 * [hold], where given, is what holding the entry does: it opens a further menu about that entry,
 * which [holdLabel] names for screen readers. [live] marks a reason that may change while the
 * menu is open (through [OverlayState.update]), so screen readers read the new one out. [info]
 * marks an entry that is only a line to read, never a thing to tap: it is drawn greyed with its
 * [blocked] text as any unusable entry is, but read out as one plain line, not as a disabled button.
 */
class MenuAction(
    val label: String,
    val blocked: String? = null,
    val hold: (() -> Unit)? = null,
    val holdLabel: String? = null,
    val live: Boolean = false,
    val info: Boolean = false,
    val run: () -> Unit,
)

// The menu's places, in units: where the panel rests, the title's line top within its first 36
// units (its line centred on an 18-unit slot 8 below the panel's top), where an entry's name and
// a blocked entry's reason hang from within the entry, an entry's least height, and how far the
// panel slides on its way in and out.
internal const val MenuTop = 80f
private const val MenuTitleRoom = 36f
private const val MenuTitleTop = 4.5f
private const val MenuEntryTop = 12f
private const val MenuReasonTop = 30f
private const val MenuEntryHeight = 48f
internal const val MenuSlide = 40f

/**
 * How bright a blocked entry's reason is. The reason is small and light, so it stands brighter
 * than a detail line would, to be read on either panel.
 */
const val ReasonAlpha = 0.8f

/**
 * A context menu: the screen dims a little and a light panel slides up into place near the top
 * while it unrolls downward to the foot of the screen, its title and entries at its top and
 * empty panel below them. A tap on the panel, entries aside, does nothing; only the dimmed page
 * around it closes the menu. Entries answer once the panel has fully unrolled, so none can be hit
 * before it is drawn. Closing runs it all back: the dimming lifts and the panel rolls up while it
 * slides down and fades, no longer scrolling, so a drag reaches the page. [close] closes it and
 * runs what it is given at once, as the close begins, so a chosen entry acts while its press still
 * shows.
 */
@Composable
internal fun MenuPanel(
    title: String,
    actions: List<MenuAction>,
    phase: OverlayPhase,
    progress: OverlayClock,
    close: (then: () -> Unit) -> Unit,
) {
    val palette = LocalPalette.current
    val open = phase != OverlayPhase.Closing
    val slide = gemUnits(MenuSlide)
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = progress.shown(Settle.Standard)
                scaleX = ScrimOvershoot
                scaleY = ScrimOvershoot
            }
            // Light enough that the page stays readable behind the panel.
            .background(palette.background.copy(alpha = 0.4f))
            .clickable(remember { MutableInteractionSource() }, indication = null, enabled = open, onClickLabel = "close menu") { close {} },
    )
    Box(
        Modifier
            // Ends above the navigation bar, so a long menu's last entries are never under it. Only
            // the bottom: on its side the panel still reaches both edges, as the scrim does.
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .padding(top = gemUnits(MenuTop))
            .fillMaxSize()
            .graphicsLayer {
                val e = progress.shown(Settle.Standard)
                translationY = slide.toPx() * (1f - e)
                alpha = e
            }
            .drawWithContent {
                val e = progress.shown(Settle.Standard)
                clipRect(bottom = size.height * e) { this@drawWithContent.drawContent() }
            }
            .lightPanel(palette)
            .swallowTaps(),
    ) {
        // On a short screen (a phone on its side) a long menu scrolls inside the panel, so every
        // action can still be reached.
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState(), enabled = open)) {
            Box(Modifier.fillMaxWidth().height(gemUnits(MenuTitleRoom))) {
                GemText(
                    title,
                    GemType.MenuTitle,
                    Modifier.padding(horizontal = gemUnits(8f)).hangFrom(MenuTitleTop, GemType.MenuTitle),
                    color = palette.background,
                )
            }
            for (action in actions) MenuEntry(action, palette, phase == OverlayPhase.Open) { close(action.run) }
        }
    }
}

/**
 * One entry of the menu, 48 units tall, its name hanging 12 down. Pressed, the name dips to 0.2
 * at the touch and comes back over seven frames; nothing is drawn behind it. An entry that cannot
 * be used stays where it is, greyed, its reason hanging at a fixed place under the name so every
 * name keeps the same place in its entry; the entry grows below to hold the reason. Only while
 * the menu stands open ([answers]) does an entry answer: not while it unrolls, nor once it closes.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MenuEntry(action: MenuAction, palette: GemPalette, answers: Boolean, choose: () -> Unit) {
    val usable = action.blocked == null && !action.info
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val dip = remember { Animatable(0f) }
    LaunchedEffect(pressed) {
        if (pressed) dip.snapTo(1f) else dip.animateTo(0f, tween(GemMotion.frames(7), easing = LinearEasing))
    }
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = gemUnits(MenuEntryHeight))
            .then(
                if (action.info) {
                    Modifier.clearAndSetSemantics { contentDescription = listOfNotNull(action.label, action.blocked).joinToString(": ") }
                } else {
                    Modifier.combinedClickable(
                        interactionSource = source,
                        indication = null,
                        enabled = usable && answers,
                        onLongClickLabel = action.holdLabel,
                        onLongClick = action.hold,
                        onClick = choose,
                    )
                },
            )
            .padding(horizontal = gemUnits(8f)),
    ) {
        GemText(
            action.label,
            GemType.MenuEntry,
            Modifier.hangFrom(MenuEntryTop, GemType.MenuEntry).graphicsLayer { alpha = 1f - 0.8f * dip.value },
            color = palette.background.copy(alpha = if (usable) 1f else 0.4f),
        )
        if (action.blocked != null) {
            GemText(
                action.blocked,
                GemType.Sub,
                // Only a reason that may change while the menu is open is a live region, so the
                // rest are read once, as the menu opens.
                Modifier.hangFrom(MenuReasonTop, GemType.Sub).padding(bottom = gemUnits(8f)).then(
                    if (action.live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                ),
                color = palette.background.copy(alpha = ReasonAlpha),
                maxLines = AllLines,
            )
        }
    }
}
