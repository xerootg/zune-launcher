package io.github.xerootg.gemstone.market

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.MarketAlbum
import io.github.xerootg.gemstone.media.MarketProvider
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketSong
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.Playable
import io.github.xerootg.gemstone.media.marketCall
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.music.MusicActions
import io.github.xerootg.gemstone.music.SongMixEntry
import io.github.xerootg.gemstone.offline.KeptGroup
import io.github.xerootg.gemstone.offline.groupEntries
import io.github.xerootg.gemstone.music.rememberMusicActions
import io.github.xerootg.gemstone.ui.LocalOverlay
import io.github.xerootg.gemstone.ui.MenuAction
import io.github.xerootg.gemstone.ui.OverlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Why a song from a catalogue cannot be played or queued. */
private const val Unplayable = "this catalogue does not offer it to play"

/** What an album's menu says while its songs are being listed. */
private const val Reading = "reading the album's songs..."

/**
 * What marketplace rows can do. Playing and queueing go through the library's own actions with
 * the library's own tracks, so they behave exactly as they do from the library: playing opens now
 * playing, and a song's menu queues and rates it. An album is played from its songs as its
 * provider lists them.
 */
internal class MarketActions(
    private val music: MusicActions,
    private val overlay: OverlayState,
    private val scope: CoroutineScope,
    val open: (Screen, HeroOrigin?) -> Unit,
) {
    fun play(songs: List<MarketSong>, index: Int = 0) {
        val playable = songs.mapNotNull { it.track }
        val start = songs.getOrNull(index)?.track?.let(playable::indexOf) ?: 0
        music.play(playable, start.coerceAtLeast(0))
    }

    fun queue(songs: List<MarketSong>) = music.playback.addToQueue(songs.mapNotNull { it.track })

    /** A song's menu: the library's own for a song that can be played, else its entries greyed. */
    fun songMenu(song: MarketSong) {
        val track = song.track ?: return overlay.show(song.title, blockedSong(Unplayable))
        music.songMenu(track)
    }

    /**
     * An album's menu: queueing its songs. It opens at once with its entries greyed while the
     * provider lists the songs, and they come alive when it has, unless the menu was closed or
     * replaced meanwhile. Should the page that opened it go first, the reading stops with it and
     * the menu closes rather than stay greyed for good.
     */
    fun albumMenu(provider: MarketProvider, album: MarketAlbum) {
        val waiting = blocked(Reading)
        overlay.show(album.title, waiting)
        scope.launch {
            val songs = try {
                tracksOf(provider, album)
            } catch (e: CancellationException) {
                if (overlay.actions === waiting) overlay.close()
                throw e
            }
            if (overlay.actions !== waiting) return@launch
            when (songs) {
                is MarketResult.Found -> overlay.show(
                    album.title,
                    listOf(
                        MenuAction("play next") { music.playback.playNext(songs.value) },
                        MenuAction("add to queue") { music.playback.addToQueue(songs.value) },
                    ) + music.offline.groupEntries(keptAlbum(provider.id, album), songs.value),
                )
                is MarketResult.Refused -> overlay.show(album.title, blocked(songs.trouble.line))
            }
        }
    }

    fun openAlbum(provider: MarketProvider, album: MarketAlbum, hero: HeroOrigin?) = open(Screen.MarketAlbumPage(provider.id, album), hero)

    fun openSong(provider: MarketProvider, song: MarketSong, hero: HeroOrigin?) = open(Screen.MarketSongPage(provider.id, song), hero)

    // An album's playable songs, or why there are none.
    private suspend fun tracksOf(provider: MarketProvider, album: MarketAlbum): MarketResult<List<Playable>> {
        val answer = withContext(Dispatchers.Default) { marketCall { provider.details?.album(album.key) ?: MarketResult.Refused(MarketTrouble.NotOffered) } }
        return when (answer) {
            is MarketResult.Refused -> answer
            is MarketResult.Found -> answer.value.songs.mapNotNull { it.track }
                .takeIf { it.isNotEmpty() }?.let { MarketResult.Found(it) } ?: MarketResult.Refused(MarketTrouble.NotOffered)
        }
    }

    // The queueing and keeping entries, in their places but greyed, with [why] under each.
    private fun blocked(why: String) = listOf(MenuAction("play next", blocked = why) {}, MenuAction("add to queue", blocked = why) {}, MenuAction("keep offline", blocked = why) {})

    // A song's entries as [blocked], with the mix entry where a song's menu has it.
    private fun blockedSong(why: String) = blocked(why).let { it.take(2) + MenuAction(SongMixEntry, blocked = why) {} + it.drop(2) }
}

/** What keeping a catalogue's album or playlist whole is filed as: the catalogue's own key for it, under the catalogue. */
internal fun keptAlbum(providerId: String, album: MarketAlbum) = KeptGroup("market $providerId ${album.key}", album.title, album.artist, album.artwork)

@Composable
internal fun rememberMarketActions(app: GemApp, open: (Screen, HeroOrigin?) -> Unit): MarketActions {
    val music = rememberMusicActions(app, open)
    val overlay = LocalOverlay.current
    val scope = rememberCoroutineScope()
    return remember(music, overlay, scope, open) { MarketActions(music, overlay, scope, open) }
}
