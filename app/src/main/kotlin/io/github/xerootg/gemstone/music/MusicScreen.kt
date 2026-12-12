package io.github.xerootg.gemstone.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import io.github.xerootg.gemstone.offline.rememberOnPhone
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.motion.HoldTiming
import io.github.xerootg.gemstone.motion.ScreenMotion
import io.github.xerootg.gemstone.motion.SectionMoves
import io.github.xerootg.gemstone.motion.gemPress
import io.github.xerootg.gemstone.sources.Account
import io.github.xerootg.gemstone.sources.troubleLine
import io.github.xerootg.gemstone.ui.AllLines
import io.github.xerootg.gemstone.ui.LetterIndex
import io.github.xerootg.gemstone.ui.Seek
import io.github.xerootg.gemstone.ui.LetterRow
import io.github.xerootg.gemstone.ui.JumpMarker
import io.github.xerootg.gemstone.ui.rememberLetterJump
import io.github.xerootg.gemstone.ui.MarkerShape
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.Lettered
import io.github.xerootg.gemstone.ui.LetteredList
import io.github.xerootg.gemstone.ui.NearEnd
import io.github.xerootg.gemstone.ui.scrubberWidth
import io.github.xerootg.gemstone.ui.RunOut
import io.github.xerootg.gemstone.ui.listFoot
import io.github.xerootg.gemstone.ui.gemUnits
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.groupLetter
import io.github.xerootg.gemstone.ui.lettered
import io.github.xerootg.gemstone.ui.rememberPullDown
import io.github.xerootg.gemstone.ui.rememberPivotState
import io.github.xerootg.gemstone.ui.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NoMusic = "no music on this phone yet"
private const val NoMusicAnywhere = "no music on this phone or your servers yet"

/**
 * The music library: artists, albums, songs and genres as a twist page, from the phone and
 * every signed-in server together. Albums and songs are read a page at a time as the list
 * nears its end. Over each section, one line for each server that cannot be read right now,
 * and a row asking for the phone's music when only servers can be listed.
 *
 * Ratings are read again each time the page opens and when a list is pulled down past its top,
 * so a song liked on the server or in another app shows here.
 */
@Composable
fun MusicScreen(app: GemApp, requestAccess: () -> Unit, open: (Screen, HeroOrigin?) -> Unit) {
    val local by app.localMedia.access.collectAsState()
    // Only music servers count here; home assistant and immich servers are accounts too, but not ones for music.
    val accounts = app.sources.accounts.collectAsState().value.filter { it.kind != Account.HOME_ASSISTANT && it.kind != Account.IMMICH }
    val troubles by app.library.troubles.collectAsState()
    val actions = rememberMusicActions(app, open)
    val palette = LocalPalette.current
    LaunchedEffect(Unit) { app.library.loadRatings() }
    val pull = rememberPullDown { app.library.loadRatings() }
    val pivot = rememberPivotState { MusicSections.size }
    // The artists and the genres come back from barely in front; the songs and albums from further.
    val shallow = ScreenMotion.ShallowSectionList.content
    GemScreen("music", contentTop = 65f, adjustContent = { if (MusicSections.getOrNull(pivot.section) in ShallowSections) shallow else it }) {
        // With no server the page is the phone's library alone, and asks for it first.
        if (!local.audio && accounts.isEmpty()) {
            GemRow(
                title = "allow music access",
                detail = "needed to list the music on this phone",
                detailLines = AllLines,
                onClick = requestAccess,
            )
            return@GemScreen
        }
        val empty = if (accounts.isEmpty()) NoMusic else NoMusicAnywhere
        HoldTiming {
            GemPivot(MusicSections, pivot = pivot, sectionMoves = { if (MusicSections[it] in SlowSections) SectionMoves.SlowStart else SectionMoves.Standard }) { page ->
                Column(Modifier.fillMaxSize().nestedScroll(pull)) {
                    if (!local.audio) {
                        GemRow(title = "allow music access", detail = "to list the music on this phone too", onClick = requestAccess)
                    }
                    // Tapping a server's line asks it again at once, rather than waiting for the
                    // app to come back.
                    for (problem in troubles) {
                        if (Shelf.Music !in problem.shelves) continue
                        Status(
                            "${problem.label}: ${troubleLine(problem.trouble)}",
                            Modifier.gemPress(highlight = palette.text, onClick = app.sources::retry),
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        when (page) {
                            0 -> Artists(actions, empty)
                            1 -> Albums(actions, empty)
                            2 -> Songs(actions, empty)
                            else -> Genres(actions, empty)
                        }
                    }
                }
            }
        }
    }
}

// Blank units above the grid's first tile; a list's first row has the [ListGap] every list has.
private const val GridGap = 20f

/** The music page's sections, and those of them (the artists and the genres) that return from barely in front. */
private val MusicSections = listOf("artists", "albums", "songs", "genres")
private val ShallowSections = setOf("artists", "genres")

/** The sections (the album grid and the genres) whose content starts slowly as it comes in from the right. */
private val SlowSections = setOf("albums", "genres")

/** The empty and loading lines stand where a list's first row would, after its gap. */
private val AfterGap: Modifier @Composable get() = Modifier.padding(top = gemUnits(ListGap))

@Composable
private fun Artists(actions: MusicActions, empty: String) {
    val list = rememberMedia(actions.source) { lettered(artists(), Artist::name) { it.id.encoded } } ?: return Status("loading", AfterGap, busy = true)
    if (list.ordered.isEmpty()) return Status(empty, AfterGap)
    LetteredList(list, topGap = ListGap) { artist ->
        val covers = rememberMedia(actions.source, artist.id) { albums(artist.id, COVERS).map(Album::artwork) }.orEmpty()
        val name = rememberPlace()
        ArtistRow(
            title = artist.name,
            covers = covers,
            name = name,
            label = actions.labelOf(artist.id),
            onPlay = { actions.playAll(artist.id) },
            onLongClick = { actions.menuFor(artist.name, artist.id) },
            onClick = { actions.open(Screen.MusicArtist(artist), HeroOrigin(artist.id.encoded, name.rect)) },
        )
    }
}

@Composable
private fun Songs(actions: MusicActions, empty: String) {
    val pages = rememberPages(actions.source) { from, count -> trackPage(from, count) }
    val list = letteredPages(pages, { it.title }) { it.id.encoded } ?: return Status("loading", AfterGap, busy = true)
    if (list.ordered.isEmpty()) return if (pages.done) Status(empty, AfterGap) else Status("loading", AfterGap, busy = true)
    val scope = rememberCoroutineScope()
    // Gathering the queue can take a while on a big server library; taps meanwhile are dropped
    // so a second one does not start a second play.
    var starting by remember { mutableStateOf(false) }
    val onPhone = actions.offline.rememberOnPhone()
    LetteredList(list, topGap = ListGap, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.title) } }) { track ->
        SongRow(
            title = track.title,
            detail = withLabel(track.artist, actions.labelOf(track.id)),
            onPhone = onPhone(track.id),
            onLongClick = { actions.songMenu(track) },
            onClick = {
                // The queue is the whole list, as far as a generous limit, not just the pages
                // scrolled through so far.
                if (!starting) {
                    starting = true
                    scope.launch {
                        try {
                            val all = pages.upTo(QUEUE_LIMIT)
                            val ordered = withContext(Dispatchers.Default) { lettered(all, { it.title }) { it.id.encoded }.ordered }
                            actions.play(ordered, ordered.indexOf(track).coerceAtLeast(0))
                        } finally {
                            starting = false
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun Genres(actions: MusicActions, empty: String) {
    // Whether there is any music at all, so an empty library reads the same here as on the
    // other pages and the genre line is kept for music that is only missing its tags.
    val (list, anyMusic) = rememberMedia(actions.source) {
        val genres = genres()
        lettered(genres, Genre::name) { it.id.encoded } to (genres.isNotEmpty() || trackPage(0, 1).isNotEmpty())
    } ?: return Status("loading", AfterGap, busy = true)
    if (list.ordered.isEmpty()) return Status(if (anyMusic) "none of your music is tagged with a genre" else empty, AfterGap)
    LetteredList(list, topGap = ListGap) { genre ->
        val covers = rememberMedia(actions.source, genre.id) { albums(genre.id, COVERS).map(Album::artwork) }.orEmpty()
        val name = rememberPlace()
        ArtistRow(
            title = genre.name,
            covers = covers,
            name = name,
            label = actions.labelOf(genre.id),
            onPlay = { actions.playAll(genre.id) },
            onLongClick = { actions.menuFor(genre.name, genre.id) },
            onClick = { actions.open(Screen.MusicGenre(genre), HeroOrigin(genre.id.encoded, name.rect)) },
        )
    }
}

@Composable
private fun Albums(actions: MusicActions, empty: String) {
    val pages = rememberPages(actions.source) { from, count -> albumPage(from, count) }
    val list = letteredPages(pages, Album::title) { it.id.encoded } ?: return Status("loading", AfterGap, busy = true)
    if (list.ordered.isEmpty()) return if (pages.done) Status(empty, AfterGap) else Status("loading", AfterGap, busy = true)
    AlbumGrid(list, actions, pages::more) { letter -> pages.seek(letter) { groupLetter(it.title) } }
}

/** How many tiny covers an artist or genre row shows. */
private const val COVERS = 10

/** The most songs playing from the songs list queues. */
private const val QUEUE_LIMIT = 5000

/**
 * Albums three across, each letter group headed by a marker in a tile of its own. Opening
 * one grows its cover into the album page's header picture.
 */
@Composable
private fun AlbumGrid(list: Lettered<Album>, actions: MusicActions, onNearEnd: () -> Unit, onSeek: suspend (String) -> Seek) {
    val state = rememberLazyGridState()
    NearEnd({ state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }, list.rows.size, onNearEnd)
    val jump = rememberLetterJump(list, onSeek, state::requestScrollToItem)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tile = (maxWidth - scrubberWidth()) / 3
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            state = state,
            modifier = Modifier.fillMaxSize().padding(end = scrubberWidth()),
            contentPadding = PaddingValues(top = gemUnits(GridGap), bottom = listFoot() + gemUnits(RunOut)),
        ) {
            items(
                list.rows,
                key = { row -> row.key },
            ) { row ->
                when (row) {
                    // A marker takes one tile, its square where a cover would be.
                    is LetterRow.Header -> JumpMarker(row.letter, MarkerShape.Grid, jump, unit = tile / 91f)
                    is LetterRow.Item -> {
                        val album = row.item
                        val cover = rememberPlace()
                        AlbumTile(
                            album = album,
                            label = actions.labelOf(album.id),
                            tile = tile,
                            cover = cover,
                            onLongClick = { actions.menuFor(album.title, album.id, keptAlbum(album)) },
                            onClick = { actions.open(Screen.MusicAlbum(album), HeroOrigin(album.id.encoded, null, cover.rect)) },
                        )
                    }
                }
            }
        }
        LetterIndex(jump, Modifier.align(Alignment.CenterEnd).padding(bottom = listFoot()))
    }
}
