package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.CoverPlace
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MarketGenre
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.NotOffered
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.coverPlaceOf
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.internetOnly
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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

class YtMusicMarketTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private var now = 1_000_000L

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() = server.shutdown()

    private fun market() = YtMusicMarket(YtMusicClient(http, server.url("/youtubei/v1/"), Locale.UK) { now }) { now }

    private fun answer(body: String) = server.enqueue(MockResponse().setBody(body).setHeader("Content-Type", "application/json"))

    private fun <T> found(result: MarketResult<T>): T = (result as? MarketResult.Found)?.value ?: throw AssertionError("refused: $result")

    private fun requestBody() = server.takeRequest().let { it to Json.parseToJsonElement(it.body.readUtf8()).jsonObject }

    @Test
    fun aCallIsAnonymousAndNamesOnlyTheClientAndTheLanguage() = runBlocking {
        answer(YtCanned.newReleases)
        found(market().newReleases(PageAsk()))
        val (request, body) = requestBody()
        assertEquals("/youtubei/v1/browse", request.requestUrl!!.encodedPath)
        assertEquals(YtMusicInterface.KEY, request.requestUrl!!.queryParameter("key"))
        assertEquals("FEmusic_new_releases_albums", body.at("browseId").str())
        assertEquals("WEB_REMIX", body.at("context", "client", "clientName").str())
        assertEquals("en", body.at("context", "client", "hl").str())
        assertEquals("GB", body.at("context", "client", "gl").str())
        assertEquals(setOf("clientName", "clientVersion", "hl", "gl"), body.at("context", "client")!!.jsonObject.keys)
        assertNull(request.getHeader("Cookie"))
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun onANetworkThatReachesOnlyHomeNothingIsAskedAndTheShelfSaysOffline() = runBlocking {
        val gated = YtMusicMarket(YtMusicClient(http.internetOnly(Gate(FakeNetwork(Reach.Local))), server.url("/youtubei/v1/"), Locale.UK) { now }) { now }
        assertEquals(MarketResult.Refused(MarketTrouble.Offline), gated.newReleases(PageAsk()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun newReleasesAreTheAlbumsOfItsGrid() = runBlocking {
        answer(YtCanned.newReleases)
        val page = found(market().newReleases(PageAsk()))
        assertEquals(listOf("New One", "New Two"), page.items.map { it.title })
        assertEquals("Björk", page.items[0].artist)
        assertEquals(2026, page.items[0].year)
        assertFalse(page.more)
        // Covers are late addresses through the source, never the service's own address.
        val cover = page.items[0].artwork!!
        assertEquals(YtMusicSource.NAME, LateAddress.artSourceOf(cover))
        assertEquals("https://lh3.googleusercontent.com/MPREb_n1=w226-h226", LateAddress.artKeyOf(cover))
    }

    @Test
    fun picksAreTheHomePagesFirstShelfAndPlaylistsTheRestFromOneAnswer() = runBlocking {
        answer(YtCanned.home)
        val market = market()
        val picks = found(market.picks(PageAsk()))
        val playlists = found(market.playlists(PageAsk()))
        assertEquals(listOf("Moon Safari"), picks.items.map { it.title })
        assertEquals("Air", picks.items[0].artist)
        assertEquals(listOf("VLPL-chill"), playlists.items.map { it.key })
        assertEquals("YouTube Music", playlists.items[0].artist)
        // The second shelf was answered from the first answer, kept for a while.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun keptAnswersAreAskedAgainOnceOld() = runBlocking {
        answer(YtCanned.home)
        answer(YtCanned.home)
        val market = market()
        found(market.picks(PageAsk()))
        now += 11 * 60_000L
        found(market.picks(PageAsk()))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun topSongsAreTheChartsFirstShelfOfSongs() = runBlocking {
        answer(YtCanned.charts)
        val songs = found(market().topSongs(PageAsk())).items
        assertEquals(listOf("Number one", "Number two"), songs.map { it.title })
        val track = songs[0].track!!
        assertEquals(MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "c-1"), track.id)
        // Queued songs carry a late address only: the stream is found inside the player.
        assertEquals(LateAddress.media(track.id), track.uri)
    }

    @Test
    fun topAlbumsAreNotOffered() = runBlocking {
        assertEquals(NotOffered, market().topAlbums(PageAsk()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun genresAreTheMoodsAndGenresAndEachListsItsAlbumsAndPlaylists() = runBlocking {
        answer(YtCanned.moodsAndGenres)
        answer(YtCanned.genrePage)
        val market = market()
        val genres = found(market.genres(PageAsk())).items
        assertEquals(listOf("Jazz", "Chill"), genres.map { it.name })
        val listed = found(market.genreAlbums(genres[0], PageAsk())).items
        assertEquals(listOf("Jazz classics", "Kind of Blue"), listed.map { it.title })
        server.takeRequest()
        val (_, body) = requestBody()
        assertEquals("FEmusic_moods_and_genres_category", body.at("browseId").str())
        assertEquals("ggMPOg1uX1", body.at("params").str())
    }

    @Test
    fun aGenreKeyCarriesItsParameters() {
        val key = YtMusicMarket.genreKey("FEmusic_x", "abc")
        assertEquals("FEmusic_x" to "abc", YtMusicMarket.genreParts(key))
        assertEquals("FEmusic_y" to null, YtMusicMarket.genreParts(YtMusicMarket.genreKey("FEmusic_y", null)))
        assertEquals("FEmusic_x", MarketGenre(key, "x").key.substringBefore('\n'))
    }

    @Test
    fun searchReadsOnWithTheTokenItWasGiven() = runBlocking {
        answer(YtCanned.searchSongs)
        answer(YtCanned.searchSongsMore)
        val market = market()
        val first = found(market.songs("air", PageAsk(0, 2)))
        assertEquals(listOf("La Femme d'Argent", "Sexy Boy"), first.items.map { it.title })
        assertEquals("Air", first.items[0].artist)
        assertEquals("Moon Safari", first.items[0].album)
        assertEquals("MPREb_a1", first.items[0].albumKey)
        assertEquals(429_000L, first.items[0].track!!.durationMs)
        assertTrue(first.more)
        val second = found(market.songs("air", PageAsk(first.next!!, 2)))
        assertEquals(listOf("Kelly Watch the Stars"), second.items.map { it.title })
        assertFalse(second.more)
        val (search, body) = requestBody()
        assertEquals("/youtubei/v1/search", search.requestUrl!!.encodedPath)
        assertEquals("air", body.at("query").str())
        assertEquals(YtMusicInterface.SEARCH_SONGS, body.at("params").str())
        assertEquals("more-1", server.takeRequest().requestUrl!!.queryParameter("continuation"))
    }

    @Test
    fun searchFindsAlbumsAndArtistsNotInTheLibrary() = runBlocking {
        answer(YtCanned.searchAlbums)
        answer(YtCanned.searchArtists)
        val market = market()
        val albums = found(market.albums("moon", PageAsk())).items
        assertEquals("Moon Safari", albums.single().title)
        assertEquals("Air", albums.single().artist)
        assertEquals(1998, albums.single().year)
        val artists = found(market.artists("air", PageAsk())).items
        assertEquals("Air", artists.single().name)
        assertNull(artists.single().artist)
    }

    @Test
    fun searchingForNothingFoundIsAnEmptyAnswer() = runBlocking {
        answer(YtCanned.searchNothing)
        val page = found(market().playlists("zzzz", PageAsk()))
        assertTrue(page.items.isEmpty())
        assertFalse(page.more)
    }

    @Test
    fun anAlbumPageListsItsSongsUnderItsArtist() = runBlocking {
        answer(YtCanned.album)
        val details = found(market().album("MPREb_a1"))
        assertEquals("Moon Safari", details.album.title)
        assertEquals("Air", details.album.artist)
        assertEquals(1998, details.album.year)
        assertEquals(listOf("La Femme d'Argent", "Sexy Boy"), details.songs.map { it.title })
        assertEquals(listOf("Air", "Air"), details.songs.map { it.artist })
        assertEquals(listOf("Moon Safari", "Moon Safari"), details.songs.map { it.album })
        assertEquals(listOf("MPREb_a1", "MPREb_a1"), details.songs.map { it.albumKey })
        assertTrue(details.songs.all { it.track != null })
        assertEquals("MPREb_a1", requestBody().second.at("browseId").str())
    }

    @Test
    fun anAlbumsSongsTakeItsCoverAndKeepItThroughTheQueue() = runBlocking {
        answer(YtCanned.album)
        val details = found(market().album("MPREb_a1"))
        val cover = LateAddress.art(YtMusicSource.NAME, "https://lh3.googleusercontent.com/a1=w226-h226")
        assertEquals(cover, details.album.artwork)
        assertEquals(listOf(cover, cover), details.songs.map { it.artwork })
        val track = details.songs[0].track!!
        assertEquals(cover, track.artwork)
        // Queued, the cover travels as the session's artwork and reads back as it was, still
        // naming the catalogue and the public picture, which the catalogue asks for at the size shown.
        val place = coverPlaceOf(track)
        assertEquals(cover, place.shared)
        assertNull(place.kept)
        val back = CoverPlace(place.shared, place.kept).artwork!!
        assertEquals(cover, back)
        assertEquals(YtMusicSource.NAME, LateAddress.artSourceOf(back))
        val source = YtMusicSource({ emptyList() })
        assertEquals("https://lh3.googleusercontent.com/a1=w512-h512", source.cover(back, 512)?.uri)
    }

    @Test
    fun aPlaylistsSongsKeepTheirOwnPictures() = runBlocking {
        answer(YtCanned.playlist)
        answer(YtCanned.playlistMore)
        val details = found(market().album("VLPL-chill"))
        assertEquals(LateAddress.art(YtMusicSource.NAME, "https://i.ytimg.com/vi/p-1=w226-h226"), details.songs[0].track!!.artwork)
    }

    @Test
    fun aPlaylistPageReadsOnToTheEndAndListsEachSongOnce() = runBlocking {
        answer(YtCanned.playlist)
        answer(YtCanned.playlistMore)
        val details = found(market().album("VLPL-chill"))
        assertEquals("Chill mix", details.album.title)
        assertEquals("YouTube Music", details.album.artist)
        assertNull(details.album.year)
        assertEquals(listOf("First", "Second", "Third"), details.songs.map { it.title })
        assertEquals(listOf("Air", "Low", "Air"), details.songs.map { it.artist })
        assertEquals(3, details.album.songCount)
        server.takeRequest()
        assertEquals("pl-more", server.takeRequest().requestUrl!!.queryParameter("continuation"))
    }

    @Test
    fun aSongIsReadFromWhatPlaysAfterIt() = runBlocking {
        answer(YtCanned.next)
        val song = found(market().song("s-1"))
        assertEquals("La Femme d'Argent", song.title)
        assertEquals("Air", song.artist)
        assertEquals("Moon Safari", song.album)
        assertEquals("MPREb_a1", song.albumKey)
        assertEquals(429_000L, song.track!!.durationMs)
        val (request, body) = requestBody()
        assertEquals("/youtubei/v1/next", request.requestUrl!!.encodedPath)
        assertEquals("s-1", body.at("videoId").str())
    }

    @Test
    fun anAnswerOfAnUnexpectedShapeSaysTheProviderNeedsAnUpdate() = runBlocking {
        val market = market()
        answer(YtCanned.unexpected)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.newReleases(PageAsk()))
        answer(YtCanned.unexpected)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.album("MPREb_gone"))
        answer(YtCanned.unexpected)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.songs("air", PageAsk()))
        answer(YtCanned.unexpected)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.song("s-1"))
        answer("<html>not json</html>")
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.genres(PageAsk()))
    }

    @Test
    fun answersWithNothingRecognisedInThemSayTheProviderNeedsAnUpdate() = runBlocking {
        val market = market()
        answer(YtCanned.renamedShelves)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.newReleases(PageAsk()))
        answer(YtCanned.renamedItems)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.picks(PageAsk()))
        answer(YtCanned.searchRenamedShelf)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.songs("air", PageAsk()))
        answer(YtCanned.albumRenamedShelf)
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market.album("MPREb_a1"))
    }

    @Test
    fun aPageWithNothingOnItIsEmptyNotChanged() = runBlocking {
        answer(YtCanned.emptyPage)
        assertTrue(found(market().newReleases(PageAsk())).items.isEmpty())
    }

    @Test
    fun twoShelvesAskingForTheSamePageAtOnceAskTheServiceOnce() = runBlocking {
        server.enqueue(MockResponse().setBody(YtCanned.home).setHeader("Content-Type", "application/json").setBodyDelay(200, TimeUnit.MILLISECONDS))
        val market = market()
        val picks = async(Dispatchers.IO) { market.picks(PageAsk()) }
        val playlists = async(Dispatchers.IO) { market.playlists(PageAsk()) }
        found(picks.await())
        found(playlists.await())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aSearchIsReadAgainOnceOld() = runBlocking {
        answer(YtCanned.searchSongs)
        answer(YtCanned.searchSongs)
        val market = market()
        found(market.songs("air", PageAsk(0, 2)))
        found(market.songs("air", PageAsk(0, 2)))
        assertEquals(1, server.requestCount)
        now += 11 * 60_000L
        found(market.songs("air", PageAsk(0, 2)))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aRequestTheInterfaceNoLongerTakesAlsoNeedsAnUpdate() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        assertEquals(MarketResult.Refused(MarketTrouble.NeedsUpdate), market().newReleases(PageAsk()))
    }

    @Test
    fun otherTroubleIsTheOrdinaryKind() = runBlocking {
        val market = market()
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(MarketResult.Refused(MarketTrouble.Failed), market.picks(PageAsk()))
        // Nobody there at all.
        server.shutdown()
        assertEquals(MarketResult.Refused(MarketTrouble.Unreachable), market.picks(PageAsk()))
    }

    @Test
    fun durationsAreReadInMinutesOrHours() {
        assertEquals(225_000L, YtMusicParser.durationMs("3:45"))
        assertEquals(3_723_000L, YtMusicParser.durationMs("1:02:03"))
        assertEquals(0L, YtMusicParser.durationMs("live"))
        assertEquals(0L, YtMusicParser.durationMs("45"))
    }

    @Test
    fun yearsCountsAndLengthsAreNotNames() {
        for (figure in listOf("2019", "1.2M views", "12 songs", "1,204 plays", "3:45", "1 hr 5 min", "45 minutes")) {
            assertTrue(figure, YtMusicParser.isFigure(figure))
        }
        for (name in listOf("2Pac", "50 Cent", "311", "10 Years", "Blink-182")) {
            assertFalse(name, YtMusicParser.isFigure(name))
        }
    }
}
