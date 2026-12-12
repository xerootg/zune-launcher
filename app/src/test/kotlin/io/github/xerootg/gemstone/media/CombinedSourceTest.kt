package io.github.xerootg.gemstone.media

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CombinedSourceTest {
    /** A source of a few named tracks, all in one album. */
    private class Fake(
        override val name: String,
        titles: List<String>,
        trouble: SourceTrouble? = null,
        override val shelves: Set<Shelf> = setOf(Shelf.Music),
        private val films: List<String> = emptyList(),
        private val knows: Boolean = false,
        private val books: List<String> = emptyList(),
        private val keepsRatings: Boolean = true,
        private val keepsAll: Boolean = false,
    ) : MediaSource {
        val tracks = titles.map {
            val id = MediaId(name, MediaId.Kind.Track, it)
            Track(id, it, "artist", null, "album", MediaId(name, MediaId.Kind.Album, "1"), null, null, 0, null, LateAddress.media(id))
        }
        var streamed: MediaId? = null
        override val access = MutableStateFlow(SourceAccess(audio = trouble == null, video = false, trouble = trouble))
        override val revision = MutableStateFlow(0)
        override suspend fun artists() = listOf(Artist(MediaId(name, MediaId.Kind.Artist, "1"), "$name artist", 1, tracks.size))
        override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()
        override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()
        override suspend fun tracks(within: MediaId) = if (within.source == name) tracks else emptyList()
        override suspend fun trackPage(from: Int, count: Int) = LocalLibrary.pageOf(tracks, from, count)
        override suspend fun genres() = emptyList<Genre>()
        override suspend fun videoPage(shelf: Shelf, from: Int, count: Int) =
            if (shelf != Shelf.Films) emptyList() else LocalLibrary.pageOf(films.map { Video(MediaId(name, MediaId.Kind.Video, it), it, 0, null, "", Shelf.Films) }, from, count)
        // Ratings kept as the phone keeps its own, in a map rather than preferences.
        private val book = LocalRatings(object : RatingFile {
            val map = HashMap<String, String>()
            override fun readAll(): Map<String, String> = HashMap(map)
            override fun write(key: String, value: String?): Boolean {
                if (value == null) map.remove(key) else map[key] = value
                return true
            }
        })
        override fun unratable(id: MediaId) = when {
            id.kind != MediaId.Kind.Track -> Unratable.NotASong
            keepsAll || (keepsRatings && id.source == name) -> null
            else -> Unratable.KeepsNone
        }
        override val ratings = book.ratings
        override suspend fun rate(id: MediaId, rating: Rating): SourceTrouble? {
            book.rate(id, rating)
            return null
        }
        override fun knowsArtists(id: MediaId) = knows && id.source == name
        override suspend fun artistInfo(id: MediaId) = ArtistInfo("about $name", emptyList(), emptyList()).takeIf { knowsArtists(id) }
        override suspend fun bookPage(from: Int, count: Int) =
            LocalLibrary.pageOf(books.map { Book(MediaId(name, MediaId.Kind.Book, it), it, "author", "", 0, null, "") }, from, count)
        override suspend fun chapters(item: MediaId) = if (item.source == name) listOf(Chapter("$name chapter", 0, 1)) else emptyList()
        override suspend fun stream(id: MediaId): Stream? {
            streamed = id
            return Stream("https://example.org/$id")
        }
    }

    private suspend fun settle(check: () -> Boolean) = withTimeout(5_000) { while (!check()) delay(10) }

    @Test
    fun aRatingIsOnlySentThroughTheSourceMadeForWhoItIsSentAs() = runBlocking {
        val before = io.github.xerootg.gemstone.net.Identity("https://music.example/", "owner", "subsonic-1")
        val after = io.github.xerootg.gemstone.net.Identity("https://music.example/", "someone", "subsonic-1")
        val server = Fake("subsonic-1", listOf("a"))
        val entries = MutableStateFlow(listOf(LabelledSource(server, "navidrome", before)))
        val combined = CombinedSource(entries)
        val a = server.tracks.single().id
        assertEquals(before, combined.identityOf("subsonic-1"))
        // The account was signed in again as someone else, its source not yet built again: a
        // rating for the new identity does not go through the source made for the old one.
        assertEquals(SourceTrouble.SignedOut, combined.rate(a, Rating.Liked, after))
        assertEquals(Rating.Neutral, server.ratings.value[a])
        assertNull(combined.rate(a, Rating.Liked, before))
        assertEquals(Rating.Liked, server.ratings.value[a])
        // Once the new source is listed, that identity is who it is.
        entries.value = listOf(LabelledSource(server, "navidrome", after))
        assertEquals(after, combined.identityOf("subsonic-1"))
        assertEquals(SourceTrouble.SignedOut, combined.rate(a, Rating.Disliked, before))
    }

    @Test
    fun mergesListsAndRoutesByTheIdsSource() = runBlocking {
        val phone = Fake("local", listOf("b", "d"))
        val server = Fake("subsonic-1", listOf("a", "c"))
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "navidrome"))))
        settle { combined.withMusic.value.size == 2 }
        assertEquals(listOf("a", "b", "c", "d"), combined.trackPage(0, 10).map { it.title })
        assertEquals(listOf("a", "c"), combined.tracks(MediaId("subsonic-1", MediaId.Kind.Album, "1")).map { it.title })
        val id = server.tracks[0].id
        combined.stream(id)
        assertEquals(id, server.streamed)
        assertNull(phone.streamed)
        assertEquals("navidrome", combined.labelOf(id))
        assertEquals(listOf("local artist", "subsonic-1 artist"), combined.artists().map { it.name })
    }

    @Test
    fun labelsOnlyWhenTwoSourcesHaveMusicAndTroublesAreNamed() = runBlocking {
        val phone = Fake("local", listOf("b"))
        val server = Fake("subsonic-1", emptyList(), trouble = SourceTrouble.Unreachable)
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "navidrome"))))
        settle { combined.troubles.value.isNotEmpty() && combined.withMusic.value.isNotEmpty() }
        assertNull(combined.labelOf(phone.tracks[0].id))
        assertEquals(listOf(SourceProblem("navidrome", SourceTrouble.Unreachable, setOf(Shelf.Music), "subsonic-1")), combined.troubles.value)
    }

    @Test
    fun filmsMergeInNameOrderAndShelvesAreGathered() = runBlocking {
        val phone = Fake("local", emptyList(), shelves = setOf(Shelf.Music, Shelf.Clips))
        val server = Fake("jellyfin-1", emptyList(), shelves = setOf(Shelf.Films, Shelf.Television), films = listOf("Alien", "Heat"))
        val other = Fake("jellyfin-2", emptyList(), shelves = setOf(Shelf.Films), films = listOf("Brazil"))
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "a"), LabelledSource(other, "b"))))
        settle { Shelf.Television in combined.offered.value && combined.revision.value > 0 }
        assertEquals(setOf(Shelf.Music, Shelf.Clips, Shelf.Films, Shelf.Television), combined.offered.value)
        assertEquals(listOf("Alien", "Brazil", "Heat"), combined.videoPage(Shelf.Films, 0, 10).map { it.title })
        assertEquals(emptyList<Video>(), combined.videoPage(Shelf.Clips, 0, 10))
    }

    @Test
    fun ratingsGoToTheTracksOwnSourceAndShowAtOnce() = runBlocking {
        val phone = Fake("local", listOf("b"))
        val server = Fake("subsonic-1", listOf("a"))
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "navidrome"))))
        val a = server.tracks[0].id
        assertNull(combined.rate(a, Rating.Liked))
        assertEquals(Rating.Liked, combined.ratings.value[a])
        assertEquals(Rating.Liked, server.ratings.value[a])
        assertEquals(Rating.Neutral, phone.ratings.value[a])
        assertEquals(Rating.Neutral, combined.ratings.value[phone.tracks[0].id])
        // A track from a source that is gone cannot be rated, and says it is signed out.
        val gone = MediaId("subsonic-2", MediaId.Kind.Track, "x")
        assertEquals(Unratable.SignedOut, combined.unratable(gone))
        assertEquals(SourceTrouble.SignedOut, combined.rate(gone, Rating.Liked))
        assertNull(combined.unratable(a))
        assertEquals(Unratable.NotASong, combined.unratable(MediaId("subsonic-1", MediaId.Kind.Video, "v")))
    }

    @Test
    fun songsOfASourceWithoutRatingsAreRatedOnThePhone() = runBlocking {
        val phone = Fake("local", listOf("b"), keepsAll = true)
        val server = Fake("subsonic-1", listOf("a"))
        val catalogue = Fake("ytmusic", listOf("v"), keepsRatings = false)
        val entries = MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "navidrome"), LabelledSource(catalogue, "YouTube Music")))
        val combined = CombinedSource(entries, phone = phone)
        val v = catalogue.tracks[0].id
        assertNull(combined.unratable(v))
        assertNull(combined.rate(v, Rating.Liked))
        assertEquals(Rating.Liked, combined.ratings.value[v])
        assertEquals(Rating.Liked, phone.ratings.value[v])
        assertEquals(Rating.Neutral, catalogue.ratings.value[v])
        // A source that keeps ratings still keeps its own.
        val a = server.tracks[0].id
        assertNull(combined.rate(a, Rating.Disliked))
        assertEquals(Rating.Disliked, server.ratings.value[a])
        assertEquals(Rating.Neutral, phone.ratings.value[a])
        assertEquals(Rating.Disliked, combined.ratings.value[a])
        // Only something that is not a song stays unrated.
        assertEquals(Unratable.NotASong, combined.unratable(MediaId("ytmusic", MediaId.Kind.Video, "x")))
        // Without the phone to keep them, such a song still cannot be rated.
        assertEquals(Unratable.KeepsNone, CombinedSource(entries).unratable(v))
    }

    @Test
    fun artistInfoGoesToTheArtistsOwnSourceOnly() = runBlocking {
        val phone = Fake("local", listOf("b"))
        val server = Fake("subsonic-1", listOf("a"), knows = true)
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(phone, "this phone"), LabelledSource(server, "navidrome"))))
        val onServer = MediaId("subsonic-1", MediaId.Kind.Artist, "1")
        val onPhone = MediaId("local", MediaId.Kind.Artist, "1")
        assertEquals(true, combined.knowsArtists(onServer))
        assertEquals(false, combined.knowsArtists(onPhone))
        assertEquals("about subsonic-1", combined.artistInfo(onServer)?.biography)
        assertNull(combined.artistInfo(onPhone))
        // A source no longer listed knows nothing.
        assertEquals(false, combined.knowsArtists(MediaId("gone", MediaId.Kind.Artist, "1")))
    }

    @Test
    fun booksMergeInNameOrderAndChaptersGoToTheirSource() = runBlocking {
        val one = Fake("abs-1", emptyList(), shelves = setOf(Shelf.Audiobooks), books = listOf("Dune", "Persuasion"))
        val two = Fake("abs-2", emptyList(), shelves = setOf(Shelf.Audiobooks, Shelf.Podcasts), books = listOf("Emma"))
        val combined = CombinedSource(MutableStateFlow(listOf(LabelledSource(one, "a"), LabelledSource(two, "b"))))
        settle { Shelf.Podcasts in combined.offered.value && combined.revision.value > 0 }
        assertEquals(listOf("Dune", "Emma", "Persuasion"), combined.bookPage(0, 10).map { it.title })
        assertEquals(listOf("abs-2 chapter"), combined.chapters(MediaId("abs-2", MediaId.Kind.Book, "Emma")).map { it.title })
    }
}
