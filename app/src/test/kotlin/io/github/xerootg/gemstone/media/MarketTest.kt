package io.github.xerootg.gemstone.media

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarketTest {
    private val nothing = PageAsk()
    private val genre = MarketGenre("rock", "Rock")

    @Test
    fun aProviderOffersNoCapabilityUnlessItSaysSo() {
        val bare = object : MarketProvider {
            override val id = "bare"
            override val name = "Bare"
        }
        assertNull(bare.music)
        assertNull(bare.details)
        assertNull(bare.search)
        assertNull(bare.apps)
    }

    @Test
    fun everyMusicShelfIsNotOfferedByDefault() = runBlocking {
        val shelves = object : MusicShelves {}
        listOf(
            shelves.newReleases(nothing),
            shelves.picks(nothing),
            shelves.topAlbums(nothing),
            shelves.topSongs(nothing),
            shelves.genres(nothing),
            shelves.genreAlbums(genre, nothing),
            shelves.genreSongs(genre, nothing),
        ).forEach { assertEquals(NotOffered, it) }
    }

    @Test
    fun detailsSearchAndAppsAreNotOfferedByDefault() = runBlocking {
        val details = object : MusicDetails {}
        val search = object : MusicSearch {}
        val apps = object : AppShelves {}
        listOf(
            details.album("a"),
            details.song("s"),
            search.albums("q", nothing),
            search.artists("q", nothing),
            search.songs("q", nothing),
            apps.lists(),
            apps.categories(nothing),
            apps.apps(MarketAppList("new", "new"), nothing),
            apps.search("q", nothing),
            apps.app("x"),
            apps.screenshots("x", nothing),
            apps.install("x"),
        ).forEach { assertEquals(NotOffered, it) }
        // A catalogue without a copy of its own has nothing to say about one.
        assertEquals(null, apps.status.value)
        assertEquals(InstallStep.Idle, apps.installing("x").value)
    }

    @Test
    fun onlyTroubleThatAskingAgainCanMendIsRetried() {
        assertEquals(
            setOf(MarketTrouble.Offline, MarketTrouble.Unreachable, MarketTrouble.Failed),
            MarketTrouble.entries.filter { it.retryable }.toSet(),
        )
    }

    @Test
    fun aPageAsksForTheShelfSizeFromTheStart() {
        assertEquals(PageAsk(0, PageAsk.PAGE), PageAsk())
    }
}
