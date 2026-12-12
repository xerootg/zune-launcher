package io.github.xerootg.gemstone.videos

import io.github.xerootg.gemstone.ui.GemList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.Series
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.Video
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.motion.HoldTiming
import io.github.xerootg.gemstone.motion.ScreenMotion
import io.github.xerootg.gemstone.motion.gemPress
import io.github.xerootg.gemstone.music.letteredPages
import io.github.xerootg.gemstone.music.rememberPages
import io.github.xerootg.gemstone.music.rememberPlace
import io.github.xerootg.gemstone.ui.AllLines
import io.github.xerootg.gemstone.ui.LetteredList
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.Lettered
import io.github.xerootg.gemstone.ui.MarkerShape
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.rememberPivotState
import io.github.xerootg.gemstone.ui.GemRow
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.groupLetter
import io.github.xerootg.gemstone.ui.lettered
import io.github.xerootg.gemstone.ui.troubleLineNow
import io.github.xerootg.gemstone.ui.Seek
import io.github.xerootg.gemstone.ui.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The section names in the videos twist, in order: server films and television when a video server
 * is signed in, the phone's own videos, and YouTube's subscription feed, subscription list and
 * search after the phone's videos when YouTube videos is switched on. Empty when only the phone's
 * videos are present (shown as a plain list without a twist).
 */
internal fun videoSections(hasServerVideos: Boolean, hasYouTubeVideos: Boolean): List<String> {
    if (!hasServerVideos && !hasYouTubeVideos) return emptyList()
    return buildList {
        if (hasServerVideos) {
            add("films")
            add("television")
        }
        add("phone")
        if (hasYouTubeVideos) {
            add("subscriptions")
            add("channels")
            add("search")
        }
    }
}

/**
 * The videos page. With only the phone's own videos it is one list of them by name; once a
 * source lists films or television, or YouTube videos is switched on, it becomes a twist page
 * with any YouTube sections (subscriptions, channels, search) after the phone's videos.
 */
@Composable
fun VideosScreen(app: GemApp, requestAccess: () -> Unit, open: (Screen, HeroOrigin?) -> Unit) {
    // The servers are built off the main thread after a cold start; the page waits for them
    // rather than laying itself out as one list and then again as a twist.
    val ready by app.sources.ready.collectAsState()
    // Followed so that adding or removing a server lays the page out again; the shelves
    // themselves are read as the sources are now, which [offered] may not yet have caught up to.
    app.library.offered.collectAsState().value
    val ytVideosOn by app.prefs.ytVideos.collectAsState()
    val actions = rememberVideoActions(app, open)
    if (!ready) return
    val shelves = app.library.shelves
    val hasServerVideos = Shelf.Films in shelves || Shelf.Television in shelves
    val sections = videoSections(hasServerVideos, ytVideosOn)
    if (sections.isEmpty()) {
        // A plain list page: the list starts where the twist page's sections do, and with no
        // twist it moves as any list page does, rising on the way in and sinking on the way back.
        GemScreen("videos", adjustContent = { PlainListMoves }) { PhoneVideos(app, actions, requestAccess) }
        return
    }
    val troubles by app.library.troubles.collectAsState()
    val listed = troubles.filter { Shelf.Films in it.shelves || Shelf.Television in it.shelves }
    val palette = LocalPalette.current
    val pivot = rememberPivotState { sections.size }
    GemScreen("videos", contentTop = 65f) {
        HoldTiming {
            GemPivot(sections, pivot = pivot) { page ->
                val section = sections[page]
                Column(Modifier.fillMaxSize()) {
                    if (section == "films" || section == "television") {
                        // Tapping a server's line asks it again at once.
                        for (problem in listed) {
                            Status(
                                "${problem.label}: ${troubleLineNow(problem.trouble, problem.keptAt)}",
                                Modifier.gemPress(highlight = palette.text, onClick = app.sources::retry),
                            )
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        when (section) {
                            "films" -> Films(app, actions, open, troubled = listed.isNotEmpty())
                            "television" -> Shows(app, open, troubled = listed.isNotEmpty())
                            "phone" -> Column { PhoneVideos(app, actions, requestAccess) }
                            "subscriptions" -> YouTubeSubscriptionsSection(app, shown = pivot.settledSection == page, open = open)
                            "channels" -> YouTubeChannelsSection(app, shown = pivot.settledSection == page, open = open)
                            else -> YouTubeSearchSection(app, open = open)
                        }
                    }
                }
            }
        }
    }
}

/** The videos page's moves when it is one plain list rather than a twist. */
internal val PlainListMoves = ScreenMotion.LibraryList.content

/**
 * Films by name; tapping one opens its page, its corner button plays it from where it was left.
 * While a server is [troubled] its line above says why the list may be short, so an empty list
 * says nothing more.
 */
@Composable
private fun Films(app: GemApp, actions: VideoActions, open: (Screen, HeroOrigin?) -> Unit, troubled: Boolean) {
    val pages = rememberPages(app.library) { from, count -> videoPage(Shelf.Films, from, count) }
    val list = letteredPages(pages, Video::sortName) { it.id.encoded }
    VideoList(list, empty = "no films on your servers yet".takeIf { !troubled }, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.sortName) } }) { film ->
        val one = listOf(film)
        val name = rememberPlace()
        val cover = rememberPlace()
        VideoRow(film, name, cover, onPlay = { actions.play(one, 0) }, onLongClick = { actions.menu(one, 0) }) {
            open(Screen.VideoDetail(film), HeroOrigin(film.id.encoded, name.rect, cover.rect))
        }
    }
}

/** Shows by name; tapping one opens its seasons. An empty list is as for [Films]. */
@Composable
private fun Shows(app: GemApp, open: (Screen, HeroOrigin?) -> Unit, troubled: Boolean) {
    val pages = rememberPages(app.library) { from, count -> showPage(from, count) }
    val list = letteredPages(pages, Series::sortName) { it.id.encoded }
    VideoList(list, empty = "no television on your servers yet".takeIf { !troubled }, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.sortName) } }) { show ->
        val name = rememberPlace()
        val cover = rememberPlace()
        SeriesRow(show, name, cover) { open(Screen.VideoShow(show), HeroOrigin(show.id.encoded, name.rect, cover.rect)) }
    }
}

/**
 * The phone's own videos by name. Tapping one plays the list from it. Without access the page
 * shows one row that asks for it; with access to only the videos the owner picked, a row on top
 * says so and lets them pick again.
 */
@Composable
private fun ColumnScope.PhoneVideos(app: GemApp, actions: VideoActions, requestAccess: () -> Unit) {
    val access by app.localMedia.access.collectAsState()
    if (!access.video) {
        GemList {
            item {
                GemRow(
                    title = "allow video access",
                    detail = "needed to list the videos on this phone",
                    detailLines = AllLines,
                    onClick = requestAccess,
                )
            }
        }
        return
    }
    if (access.videoLimited) {
        GemRow(
            title = "showing the videos you picked",
            detail = "tap to pick others, or to allow all videos",
            detailLines = AllLines,
            onClick = requestAccess,
        )
    }
    val pages = rememberPages(app.library) { from, count -> videoPage(Shelf.Clips, from, count) }
    val list = letteredPages(pages, Video::sortName) { it.id.encoded }
    val empty = if (access.videoLimited) "no videos among what you picked" else "no videos on this phone yet"
    val scope = rememberCoroutineScope()
    // Reading the rest of a long list takes a moment; a second tap meanwhile is dropped.
    var starting by remember { mutableStateOf(false) }
    VideoList(list, Modifier.weight(1f), empty, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.sortName) } }) { video ->
        VideoRow(video) {
            if (starting) return@VideoRow
            starting = true
            scope.launch {
                try {
                    // The whole list plays, not just the part scrolled through so far.
                    val ordered = withContext(Dispatchers.Default) { lettered(pages.upTo(QUEUE_LIMIT), Video::sortName) { it.id.encoded }.ordered }
                    actions.play(ordered, ordered.indexOf(video).coerceAtLeast(0))
                } finally {
                    starting = false
                }
            }
        }
    }
}

/** A list of videos in picture rows, with markers as tall as the rows; null while it is read, and [empty] when there is nothing. */
@Composable
private fun <T> VideoList(
    list: Lettered<T>?,
    modifier: Modifier = Modifier,
    empty: String?,
    onNearEnd: () -> Unit,
    onSeek: suspend (String) -> Seek,
    row: @Composable (item: T) -> Unit,
) {
    LetteredList(list, modifier, MarkerShape.Picture, empty, onNearEnd, onSeek, row)
}

/** The most videos playing from the phone's list queues. */
private const val QUEUE_LIMIT = 2000
