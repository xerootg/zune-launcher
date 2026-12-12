package io.github.xerootg.gemstone.sources.subsonic

import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.ServerCalls
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class SubsonicSourceTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val auth = SubsonicAuth.Token("owner", "abcdef", SubsonicAuth.tokenFor("hunter2", "abcdef"))
    private val warnings = ArrayList<String>()

    // The source's clock, moved on by hand past the time a failed server is left alone.
    private var now = 1_000_000L

    private fun later() {
        now += ServerCalls.FAIL_FAST_MS + 1
    }

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() = server.shutdown()

    private fun source(signedIn: Boolean = true) =
        SubsonicSource("subsonic-1", SubsonicClient(http, server.url("/"), auth.takeIf { signedIn }), warnings::add) { now }

    private fun answer(body: String) = server.enqueue(MockResponse().setBody(body).setHeader("Content-Type", "application/json"))

    private fun id(kind: MediaId.Kind, key: String) = MediaId("subsonic-1", kind, key)

    @Test
    fun artistsComeSortedByName() = runBlocking {
        answer(Canned.artists)
        val artists = source().artists()
        assertEquals(listOf("Air", "Björk"), artists.map { it.name })
        assertEquals(id(MediaId.Kind.Artist, "ar-1"), artists[0].id)
        assertEquals(3, artists[1].albumCount)
        val request = server.takeRequest().requestUrl!!
        assertEquals("/rest/getArtists.view", request.encodedPath)
        assertEquals("abcdef", request.queryParameter("s"))
    }

    @Test
    fun artistAlbumsCarryLateArtwork() = runBlocking {
        answer(Canned.artist)
        val albums = source().albums(id(MediaId.Kind.Artist, "ar-1"))
        assertEquals(listOf("Moon Safari", "Talkie Walkie"), albums.map { it.title })
        assertEquals(1998, albums[0].year)
        val art = albums[0].artwork!!
        // Nothing that signs a request is in an item.
        assertFalse(art.contains("abcdef"))
        assertEquals("subsonic-1", LateAddress.artSourceOf(art))
        assertEquals("al-1", LateAddress.artKeyOf(art))
        assertEquals("ar-1", server.takeRequest().requestUrl!!.queryParameter("id"))
    }

    @Test
    fun albumTracksPlayInAlbumOrderWithLateAddresses() = runBlocking {
        answer(Canned.album)
        val tracks = source().tracks(id(MediaId.Kind.Album, "al-2"))
        assertEquals(listOf("Venus", "Alpha Beta Gaga", "Bonus"), tracks.map { it.title })
        val venus = tracks[0]
        assertEquals(239_000L, venus.durationMs)
        assertEquals(1, venus.trackNumber)
        assertEquals(id(MediaId.Kind.Album, "al-2"), venus.albumId)
        assertEquals(venus.id, LateAddress.mediaOf(venus.uri))
        assertFalse(venus.uri.contains("abcdef"))
        assertEquals("/rest/getAlbum.view", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test
    fun artistTracksAreGatheredAlbumByAlbum() = runBlocking {
        answer(Canned.artist)
        answer(Canned.oneAlbum)
        answer(Canned.album)
        val tracks = source().tracks(id(MediaId.Kind.Artist, "ar-1"))
        // Moon Safari first by name, then Talkie Walkie in its own order.
        assertEquals(listOf("La Femme d'Argent", "Venus", "Alpha Beta Gaga", "Bonus"), tracks.map { it.title })
        assertEquals(3, server.requestCount)
    }

    @Test
    fun albumPagesAskTheServerForThatSlice() = runBlocking {
        answer(Canned.albumList("A", "B"))
        val page = source().albumPage(100, 50)
        assertEquals(listOf("A", "B"), page.map { it.title })
        val request = server.takeRequest().requestUrl!!
        assertEquals("/rest/getAlbumList2.view", request.encodedPath)
        assertEquals("alphabeticalByName", request.queryParameter("type"))
        assertEquals("100", request.queryParameter("offset"))
        assertEquals("50", request.queryParameter("size"))
    }

    @Test
    fun longPagesAreSplitAtTheServersLimit() = runBlocking {
        answer(Canned.albumList(*Array(SubsonicSource.MAX_PAGE) { "x$it" }))
        answer(Canned.albumList("last"))
        val page = source().albumPage(0, 600)
        assertEquals(SubsonicSource.MAX_PAGE + 1, page.size)
        assertEquals("500", server.takeRequest().requestUrl!!.queryParameter("size"))
        val second = server.takeRequest().requestUrl!!
        assertEquals("500", second.queryParameter("offset"))
        assertEquals("100", second.queryParameter("size"))
    }

    @Test
    fun trackPagesUseTheEmptySearch() = runBlocking {
        answer(Canned.songs("searchResult3", "one", "two"))
        val page = source().trackPage(200, 100)
        assertEquals(listOf("one", "two"), page.map { it.title })
        val request = server.takeRequest().requestUrl!!
        assertEquals("/rest/search3.view", request.encodedPath)
        assertEquals("", request.queryParameter("query"))
        assertEquals("200", request.queryParameter("songOffset"))
        assertEquals("100", request.queryParameter("songCount"))
        assertEquals("0", request.queryParameter("albumCount"))
    }

    @Test
    fun videosAmongSongsNeitherEndTheListNorShiftIt() = runBlocking {
        val source = source()
        // A full first page with a video in it: it is not the end, and the song still missing
        // is read from the server's next place.
        answer(Canned.songs("searchResult3", "a", "film", "b", videos = setOf("film")))
        answer(Canned.songs("searchResult3", "c"))
        assertEquals(listOf("a", "b", "c"), source.trackPage(0, 3).map { it.title })
        assertEquals("3", server.takeRequest().requestUrl!!.queryParameter("songCount"))
        val second = server.takeRequest().requestUrl!!
        assertEquals("3", second.queryParameter("songOffset"))
        assertEquals("1", second.queryParameter("songCount"))
        // The next page carries on from the server's place after "c", not from three.
        answer(Canned.songs("searchResult3", "d", "e"))
        assertEquals(listOf("d", "e"), source.trackPage(3, 2).map { it.title })
        assertEquals("4", server.takeRequest().requestUrl!!.queryParameter("songOffset"))
    }

    @Test
    fun genresSkipBlanksAndListTheirSongsAndAlbums() = runBlocking {
        val source = source()
        answer(Canned.genres)
        val genres = source.genres()
        assertEquals(listOf("Electronic", "Rock"), genres.map { it.name })
        assertEquals(id(MediaId.Kind.Genre, "Rock"), genres[1].id)
        server.takeRequest()

        answer(Canned.songs("songsByGenre", "riff"))
        assertEquals(listOf("riff"), source.tracks(genres[1].id).map { it.title })
        assertEquals("Rock", server.takeRequest().requestUrl!!.queryParameter("genre"))

        answer(Canned.albumList("Loud"))
        assertEquals(listOf("Loud"), source.albums(genres[1].id, limit = 10).map { it.title })
        val request = server.takeRequest().requestUrl!!
        assertEquals("byGenre", request.queryParameter("type"))
        assertEquals("10", request.queryParameter("size"))
    }

    @Test
    fun repeatedQuestionsAreAnsweredFromRecentAnswers() = runBlocking {
        val source = source()
        answer(Canned.artist)
        source.albums(id(MediaId.Kind.Artist, "ar-1"))
        source.albums(id(MediaId.Kind.Artist, "ar-1"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anErrorAboutOneItemEmptiesOnlyThatAnswer() = runBlocking {
        val source = source()
        answer(Canned.notFound)
        assertTrue(source.tracks(id(MediaId.Kind.Album, "gone")).isEmpty())
        assertNull(source.access.value.trouble)
        assertTrue(source.access.value.audio)
        assertEquals(0, source.revision.value)
    }

    @Test
    fun serverErrorEmptiesTheListAndSaysWhy() = runBlocking {
        val source = source()
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(source.artists().isEmpty())
        assertEquals(SourceTrouble.Failed, source.access.value.trouble)
        assertFalse(source.access.value.audio)
        // The warning names the trouble, never an address.
        assertTrue(warnings.none { it.contains("http") || it.contains("abcdef") })
    }

    @Test
    fun wrongPasswordWhileListingSaysSo() = runBlocking {
        val source = source()
        answer(Canned.wrongPassword)
        assertTrue(source.artists().isEmpty())
        assertEquals(SourceTrouble.WrongSignIn, source.access.value.trouble)
        assertFalse(source.access.value.audio)
    }

    @Test
    fun theFailedCallAnsweringEndsTheTroubleAndAsksScreensAgainOnce() = runBlocking {
        val source = source()
        server.enqueue(MockResponse().setResponseCode(500))
        source.genres()
        val before = source.revision.value
        later()
        answer(Canned.genres)
        source.genres()
        assertNull(source.access.value.trouble)
        assertTrue(source.access.value.audio)
        assertEquals(before + 1, source.revision.value)
        // Later answers are ordinary.
        answer(Canned.artists)
        source.artists()
        assertEquals(before + 1, source.revision.value)
    }

    @Test
    fun oneCallFailingWhileOthersWorkSettles() = runBlocking {
        val source = source()
        val before = source.revision.value
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(500))
            assertTrue(source.genres().isEmpty())
            later()
            // A different question each time, so none is answered from memory.
            answer(Canned.artist)
            assertEquals(2, source.albums(id(MediaId.Kind.Artist, "ar-$it")).size)
        }
        // The trouble stays shown, and screens are not told to reload over and over.
        assertEquals(SourceTrouble.Failed, source.access.value.trouble)
        assertEquals(before, source.revision.value)
    }

    @Test
    fun refreshClearsTroubleAndAsksAgainOnceTheServerHasRested() = runBlocking {
        val source = source()
        server.enqueue(MockResponse().setResponseCode(500))
        source.genres()
        val before = source.revision.value
        // Coming back moments after the failure leaves the server alone.
        source.refresh()
        assertEquals(SourceTrouble.Failed, source.access.value.trouble)
        assertEquals(before, source.revision.value)
        later()
        source.refresh()
        assertNull(source.access.value.trouble)
        assertEquals(before + 1, source.revision.value)
    }

    @Test
    fun aFailedServerIsNotAskedAgainForAWhile() = runBlocking {
        val source = source()
        answer(Canned.artists)
        source.artists()
        // The server goes away.
        val port = server.port
        server.shutdown()
        assertTrue(source.genres().isEmpty())
        // Every new question fails at once with the same trouble; out of reach, kept answers still serve.
        assertTrue(source.albumPage(0, 10).isEmpty())
        assertEquals(SourceTrouble.Unreachable, source.access.value.trouble)
        assertEquals(2, source.artists().size)
        // Afterwards the server is asked again.
        server = MockWebServer().apply { start(port) }
        later()
        answer(Canned.albumList("A"))
        assertEquals(1, source.albumPage(0, 10).size)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aServerErrorStopsAnswersKeptFromBeforeBeingGiven() = runBlocking {
        val source = source()
        answer(Canned.artists)
        source.artists()
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(source.genres().isEmpty())
        assertEquals(SourceTrouble.Failed, source.access.value.trouble)
        // Not out of reach: what was kept in memory before is not given as if nothing were wrong.
        assertTrue(source.artists().isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun retryAsksAFailedServerAtOnce() = runBlocking {
        val source = source()
        server.enqueue(MockResponse().setResponseCode(500))
        source.genres()
        val before = source.revision.value
        source.retry()
        assertNull(source.access.value.trouble)
        assertEquals(before + 1, source.revision.value)
        answer(Canned.genres)
        assertEquals(2, source.genres().size)
        // With nothing wrong, retrying asks nothing.
        source.retry()
        assertEquals(before + 1, source.revision.value)
    }

    @Test
    fun deadServerIsUnreachableAndNeverThrows() = runBlocking {
        val source = source()
        server.shutdown()
        assertTrue(source.artists().isEmpty())
        assertEquals(SourceTrouble.Unreachable, source.access.value.trouble)
    }

    @Test
    fun signedOutAsksNothing() = runBlocking {
        val source = source(signedIn = false)
        assertTrue(source.artists().isEmpty())
        assertEquals(SourceTrouble.SignedOut, source.access.value.trouble)
        assertNull(source.stream(id(MediaId.Kind.Track, "s-1")))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun streamAndCoverAddressesAreSignedOnlyWhenAsked() = runBlocking {
        val source = source()
        val stream = source.stream(id(MediaId.Kind.Track, "s-2"))!!.uri.toHttpUrl()
        assertEquals("/rest/stream.view", stream.encodedPath)
        assertEquals("s-2", stream.queryParameter("id"))
        assertEquals(auth.token, stream.queryParameter("t"))
        // Another source's items are not this one's to sign.
        assertNull(source.stream(MediaId("local", MediaId.Kind.Track, "s-2")))

        val cover = source.cover(LateAddress.art("subsonic-1", "al-1"), 256)!!.uri.toHttpUrl()
        assertEquals("/rest/getCoverArt.view", cover.encodedPath)
        assertEquals("al-1", cover.queryParameter("id"))
        assertEquals("256", cover.queryParameter("size"))
        assertNull(source.cover(LateAddress.art("subsonic-2", "al-1"), 256))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aFinishedTrackIsScrobbled() = runBlocking {
        answer(Canned.ping)
        source().played(id(MediaId.Kind.Track, "s-2"))
        val request = server.takeRequest().requestUrl!!
        assertEquals("/rest/scrobble.view", request.encodedPath)
        assertEquals("s-2", request.queryParameter("id"))
        assertEquals("true", request.queryParameter("submission"))
    }

    @Test
    fun olderServersNumericIdsAreRead() = runBlocking {
        answer(Canned.numericIds)
        assertEquals("12", source().artists().single().id.key)
    }
}
