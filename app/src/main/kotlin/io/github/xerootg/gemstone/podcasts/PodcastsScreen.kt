package io.github.xerootg.gemstone.podcasts

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import io.github.xerootg.gemstone.Screen
import io.github.xerootg.gemstone.GemApp
import io.github.xerootg.gemstone.media.Book
import io.github.xerootg.gemstone.media.SourceProblem
import io.github.xerootg.gemstone.media.Podcast
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.motion.HeroOrigin
import io.github.xerootg.gemstone.motion.HoldTiming
import io.github.xerootg.gemstone.motion.gemPress
import io.github.xerootg.gemstone.music.PictureRow
import io.github.xerootg.gemstone.music.SongRow
import io.github.xerootg.gemstone.offline.rememberOnPhone
import io.github.xerootg.gemstone.music.countOf
import io.github.xerootg.gemstone.music.letteredPages
import io.github.xerootg.gemstone.music.rememberPages
import io.github.xerootg.gemstone.music.rememberPlace
import io.github.xerootg.gemstone.sources.Account
import io.github.xerootg.gemstone.sources.feeds.FeedSource
import io.github.xerootg.gemstone.ui.LetteredList
import io.github.xerootg.gemstone.ui.LocalPalette
import io.github.xerootg.gemstone.ui.MarkerShape
import io.github.xerootg.gemstone.ui.GemPivot
import io.github.xerootg.gemstone.ui.GemScreen
import io.github.xerootg.gemstone.ui.groupLetter
import io.github.xerootg.gemstone.ui.rememberPullDown
import io.github.xerootg.gemstone.ui.troubleLineNow
import io.github.xerootg.gemstone.ui.Status

/**
 * The podcasts page: a twist of podcasts and audiobooks, the podcasts subscribed to by feed
 * address on this phone together with those of every server that has them, each list read a
 * page at a time as it nears its end, with a line over both for each source that cannot be read
 * now. The podcasts start with a row to add one by its feed address; the audiobooks, until a
 * server with them is signed in, are one row that leads to signing in to one.
 *
 * Opening the page has every source read again what it has not read for a while (feeds, a sync
 * server); pulling a list down past its top has them read everything again.
 */
@Composable
fun PodcastsScreen(app: GemApp, open: (Screen, HeroOrigin?) -> Unit) {
    // The servers are built off the main thread after a cold start; the page waits for them
    // rather than showing the sign-in row and then the list in its place.
    val ready by app.sources.ready.collectAsState()
    // Followed so that adding or removing a server lays the page out again.
    app.library.offered.collectAsState().value
    LaunchedEffect(Unit) { app.library.freshen(Shelf.Podcasts, force = false) }
    // A server keeping both reads both again, so asking for podcasts is enough.
    val pull = rememberPullDown { app.library.freshen(Shelf.Podcasts, force = true) }
    if (!ready) return
    val books = Shelf.Audiobooks in app.library.shelves
    val actions = rememberSpokenActions(app, open)
    val troubles by app.library.troubles.collectAsState()
    val listed = troubles.filter { Shelf.Podcasts in it.shelves || Shelf.Audiobooks in it.shelves }
    val palette = LocalPalette.current
    GemScreen("podcasts", contentTop = 65f) {
        HoldTiming {
            GemPivot(listOf("podcasts", "audiobooks")) { page ->
                Column(Modifier.fillMaxSize().nestedScroll(pull)) {
                    // Tapping a server's line asks it again at once.
                    for (problem in listed) {
                        Status(
                            "${problem.label}: ${lineOf(problem)}",
                            Modifier.gemPress(highlight = palette.text, onClick = app.sources::retry),
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        when {
                            page == 0 -> Podcasts(app, open, troubled = listed.isNotEmpty())
                            books -> Books(app, actions, open, troubled = listed.isNotEmpty())
                            else -> SongRow(
                                "add an audiobookshelf server",
                                "sign in to one for audiobooks",
                                onLongClick = null,
                            ) { open(Screen.Account(null, Account.AUDIOBOOKSHELF), null) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A row to add a podcast by its feed address, then podcasts by name; tapping one opens its
 * episodes. While a source is [troubled] its line above says why the list may be short.
 */
@Composable
private fun Podcasts(app: GemApp, open: (Screen, HeroOrigin?) -> Unit, troubled: Boolean) {
    Column(Modifier.fillMaxSize()) {
        // On the grid of a two-line list row, its detail kept to one line.
        SongRow("add a podcast", "by feed address; your subscriptions", onLongClick = null) { open(Screen.Feeds, null) }
        Box(Modifier.weight(1f)) { PodcastList(app, open, troubled) }
    }
}

@Composable
private fun PodcastList(app: GemApp, open: (Screen, HeroOrigin?) -> Unit, troubled: Boolean) {
    val pages = rememberPages(app.library) { from, count -> podcastPage(from, count) }
    val list = letteredPages(pages, Podcast::sortName) { it.id.encoded }
    val empty = "no podcasts yet: add one by its feed address".takeIf { !troubled }
    LetteredList(list, marker = MarkerShape.Picture, empty = empty, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.sortName) } }) { podcast ->
        val name = rememberPlace()
        val cover = rememberPlace()
        val line = listOf(podcast.author, countOf(podcast.episodeCount, "episode", "episodes")).filter { it.isNotEmpty() }.joinToString(" · ")
        PictureRow(podcast.title, line, podcast.artwork, Modifier, name, cover) {
            open(Screen.PodcastShow(podcast), HeroOrigin(podcast.id.encoded, name.rect, cover.rect))
        }
    }
}

/** Audiobooks by name; tapping one opens its page, holding one offers to play it. An empty list is as for [Podcasts]. */
@Composable
private fun Books(app: GemApp, actions: SpokenActions, open: (Screen, HeroOrigin?) -> Unit, troubled: Boolean) {
    val pages = rememberPages(app.library) { from, count -> bookPage(from, count) }
    val list = letteredPages(pages, Book::sortName) { it.id.encoded }
    val onPhone = app.offline.rememberOnPhone()
    val empty = "no audiobooks on your servers yet".takeIf { !troubled }
    LetteredList(list, marker = MarkerShape.Picture, empty = empty, onNearEnd = pages::more, onSeek = { letter -> pages.seek(letter) { groupLetter(it.sortName) } }) { book ->
        val name = rememberPlace()
        val cover = rememberPlace()
        val one = listOf(book)
        PictureRow(book.title, bookLine(book), book.artwork, Modifier, name, cover, onPhone = onPhone(book.id), onLongClick = { actions.menu(one, 0) }) {
            open(Screen.Audiobook(book), HeroOrigin(book.id.encoded, name.rect, cover.rect))
        }
    }
}

// Feeds failing together are not a server, and their line says so.
@Composable
private fun lineOf(problem: SourceProblem) =
    if (problem.source == FeedSource.NAME) FeedSource.everyFeedLine(problem.trouble) else troubleLineNow(problem.trouble, problem.keptAt)
