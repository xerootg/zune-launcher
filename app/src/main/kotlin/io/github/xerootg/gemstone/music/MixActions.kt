package io.github.xerootg.gemstone.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.ArtistNames
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MixSeed
import io.github.xerootg.gemstone.media.MixStart
import io.github.xerootg.gemstone.media.Mixes
import io.github.xerootg.gemstone.media.Playable
import io.github.xerootg.gemstone.media.artistOf
import io.github.xerootg.gemstone.media.mixable
import io.github.xerootg.gemstone.media.mixerOf
import io.github.xerootg.gemstone.media.retryable
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.OverlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The entry in a song's hold menu that starts a mix from it. */
const val SongMixEntry = "start a mix from this song"

/** What the menu of a mix being asked for, or one that could not start, offers in place of starting it. */
private const val MixEntry = "start a mix"

/** Why nothing makes mixes while no catalogue that does is switched on. */
const val MixesOff = "switch on youtube music in settings"

/**
 * Why a mix cannot be started from [seed] without asking anyone, or null when it can be asked
 * for: only songs seed one, only while the catalogue [mixer] (its id, null when none is switched
 * on) is, and an untagged artist names no one to match, unless the song is the catalogue's own.
 */
fun mixBlocked(seed: MixSeed, mixer: String?): String? = when {
    seed is MixSeed.Song && !mixable(seed.song) -> "only songs start a mix"
    mixer == null -> MixesOff
    seed is MixSeed.Song && seed.song.id.source != mixer && ArtistNames.placeholder(artistOf(seed.song)) ->
        "its artist is not tagged, so nothing can be matched to mix from"
    seed is MixSeed.Artist && ArtistNames.placeholder(seed.name) -> "this artist is not tagged, so nothing can be matched to mix from"
    else -> null
}

/** The one line for a mix that did not start, from [seed]. */
fun mixLine(start: MixStart, seed: MixSeed): String {
    val what = if (seed is MixSeed.Artist) "this artist" else "this song"
    return when (start) {
        MixStart.Off -> MixesOff
        is MixStart.NoMatch -> "${start.name}: no sure match for $what"
        is MixStart.Empty -> "${start.name}: no mix of $what"
        is MixStart.Refused -> "${start.name}: " + when (start.trouble) {
            MarketTrouble.NotOffered -> "no mix of $what"
            // The provider's own lines, less the tap they offer: the menu has its own entry for that.
            else -> start.trouble.line.substringBefore(';')
        }
        is MixStart.Started -> ""
    }
}

/**
 * Starting mixes from the screens. A tap opens a menu at once, named after the song or artist,
 * whose greyed entry says the catalogue is being asked; closing it lets the mix go, so one never
 * starts after the owner has turned away. What comes back replaces the queue through [play] and
 * is kept going by [mixes]; a mix that cannot start says why in that same entry, with a way to
 * try again where trying again can help.
 */
class MixActions(
    private val mixes: Mixes,
    private val market: StateFlow<List<MarketProvider>>,
    private val overlay: OverlayState,
    private val scope: CoroutineScope,
    private val play: (List<Playable>) -> Unit,
) {
    /** Why a mix from [seed] cannot be started now, or null. */
    fun blocked(seed: MixSeed): String? = mixBlocked(seed, mixerOf(market.value)?.id)

    /** A song's menu entry, greyed with the reason when it cannot be used. */
    fun songEntry(song: Playable): MenuAction {
        val seed = MixSeed.Song(song)
        return MenuAction(SongMixEntry, blocked(seed)) { start(song.title, seed) }
    }

    /** Asks for a mix from [seed], its menu named [title], and plays it if it comes while that menu is still open. */
    fun start(title: String, seed: MixSeed) {
        // Live, so a screen reader hears the answer take the place of the wait.
        val waiting = listOf(MenuAction(MixEntry, blocked = "asking for a mix", live = true) {})
        overlay.show(title, waiting)
        scope.launch {
            try {
                val started = mixes.start(seed)
                if (overlay.actions !== waiting) return@launch
                if (started is MixStart.Started) {
                    overlay.close()
                    mixes.play(started, play)
                } else {
                    val again = (started as? MixStart.Refused)?.trouble?.retryable == true
                    val line = MenuAction(MixEntry, blocked = mixLine(started, seed), live = true) {}
                    overlay.update(listOfNotNull(line, if (again) MenuAction("try again") { start(title, seed) } else null))
                }
            } finally {
                // The page was left while asking: its menu goes too, rather than wait for nothing.
                if (overlay.actions === waiting) overlay.close()
            }
        }
    }
}

/** Mix actions for a screen that plays what comes back with [play]. */
@Composable
fun rememberMixActions(app: GemApp, play: (List<Playable>) -> Unit): MixActions {
    val overlay = LocalOverlay.current
    val scope = rememberCoroutineScope()
    return remember(app, overlay, scope) { MixActions(app.mixes, app.market, overlay, scope, play) }
}
