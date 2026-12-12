package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.Album
import io.github.xerootg.gemstone.media.ArtistLookups
import io.github.xerootg.gemstone.media.Artist
import io.github.xerootg.gemstone.media.CombinedSource
import io.github.xerootg.gemstone.media.Genre
import io.github.xerootg.gemstone.media.LabelledSource
import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.LocalLibrary
import io.github.xerootg.gemstone.media.MarketResult
import io.github.xerootg.gemstone.media.MarketTrouble
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.MediaSource
import io.github.xerootg.gemstone.media.PageAsk
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceAccess
import io.github.xerootg.gemstone.media.Track
import io.github.xerootg.gemstone.sources.AccountStore
import io.github.xerootg.gemstone.sources.CatalogueSwitch
import io.github.xerootg.gemstone.sources.KeyValues
import io.github.xerootg.gemstone.sources.SecretBox
import io.github.xerootg.gemstone.sources.Sources
import io.github.xerootg.gemstone.sources.SwitchedCatalogue
import io.github.xerootg.gemstone.sources.feeds.FeedCanned
import io.github.xerootg.gemstone.sources.feeds.FeedFetcher
import io.github.xerootg.gemstone.sources.feeds.FeedSource
import io.github.xerootg.gemstone.sources.feeds.FeedStore
import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClientInfo
import io.github.xerootg.gemstone.music.ArtistFill
import io.github.xerootg.gemstone.music.CatalogueSide
import io.github.xerootg.gemstone.music.SourceSide
import io.github.xerootg.gemstone.music.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit

private class MapValues : KeyValues {
    private val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

// No account is ever saved here, so nothing is ever sealed.
private object PlainBox : SecretBox {
    override fun seal(plain: String) = plain
    override fun open(sealed: String) = sealed
}

// The phone's own music, of which there is none.
private object NoMedia : MediaSource {
    override val name = "phone"
    override val shelves = emptySet<Shelf>()
    override val access = MutableStateFlow(SourceAccess(audio = true, video = false))
    override val revision = MutableStateFlow(0)
    override suspend fun artists() = emptyList<Artist>()
    override suspend fun albums(within: MediaId, limit: Int) = emptyList<Album>()
    override suspend fun albumPage(from: Int, count: Int) = emptyList<Album>()
    override suspend fun tracks(within: MediaId) = emptyList<Track>()
    override suspend fun trackPage(from: Int, count: Int) = emptyList<Track>()
    override suspend fun genres() = emptyList<Genre>()
}

/** With the catalogue switched off it does not exist, and nothing ever reaches the service. */
class YtMusicOffTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var made = 0

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        // Whatever is asked answers, so a request that got out would be counted, not hang.
        repeat(8) { server.enqueue(MockResponse().setBody(YtCanned.newReleases)) }
    }

    @After
    fun stop() {
        scope.cancel()
        server.shutdown()
    }

    // Everything the catalogue would reach goes to the mock server: its catalogue calls and, in
    // place of the extractor, a stream lookup made through the same client.
    // The stand-in refuses once switched off, as the extractor's downloader does.
    private fun catalogue(): SwitchedCatalogue {
        made++
        val off = AtomicBoolean(false)
        val streams = AudioStreams { videoId ->
            if (off.get()) throw IOException("switched off")
            http.newCall(okhttp3.Request.Builder().url(server.url("/stream/$videoId")).build()).execute().close()
            emptyList()
        }
        return switchedCatalogue(off, YtMusicSource(streams), YtMusicClient(http, server.url("/youtubei/v1/"), Locale.UK, off = off))
    }

    @Test
    fun switchedOffNothingIsMadeAndTheServiceHearsNothing() = runBlocking {
        val on = MutableStateFlow(false)
        val switch = CatalogueSwitch(on, scope, ::catalogue)
        val entries = MutableStateFlow(switch.catalogues.value.map { LabelledSource(it.source, it.label) })
        val library = CombinedSource(entries)
        assertTrue(switch.catalogues.value.isEmpty())
        // A song and a cover left in the queue from when it was on find no source to ask.
        val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "v-1")
        assertNull(library.stream(song))
        assertNull(library.cover(LateAddress.art(YtMusicSource.NAME, "https://lh3.googleusercontent.com/x=w60-h60"), 256))
        assertEquals(false, library.passesOver(song))
        assertEquals(false, library.forgetStream(song))
        delay(100)
        assertEquals(0, made)
        assertEquals(0, server.requestCount)
    }

    // The app's own wiring: the switch's catalogues handed to the sources, as the app does.
    private fun sources(on: MutableStateFlow<Boolean>, store: AccountStore = AccountStore(MapValues(), PlainBox), answersDir: java.io.File? = null): Sources {
        val feeds = FeedSource(FeedStore(MemoryBlobs(), MemoryBlobs()) { 0 }, FeedFetcher(http, FeedCanned.parser()), {})
        return Sources(NoMedia, feeds, store, http, JellyfinClientInfo("1", "test"), CatalogueSwitch(on, scope, ::catalogue).catalogues, answersDir = answersDir)
    }

    @Test
    fun aSavedServerIsBuiltAtTheStartWithItsAnswersKeptInAFolderOfItsOwn() = runBlocking {
        val store = AccountStore(MapValues(), PlainBox)
        val account = io.github.xerootg.gemstone.sources.Account("subsonic-1", "subsonic", server.url("/").toString(), "owner", "music")
        store.save(account, "")
        val dir = java.nio.file.Files.createTempDirectory("answers").toFile()
        // A folder left by an earlier version, under the account's id alone.
        dir.resolve("subsonic-1").mkdirs()
        val sources = sources(MutableStateFlow(false), store, dir)
        withTimeout(2_000) { while (!sources.ready.value) delay(10) }
        assertTrue("subsonic-1" in sources.library.names.value)
        withTimeout(2_000) { while (dir.resolve("subsonic-1").exists()) delay(10) }
        dir.deleteRecursively()
        Unit
    }

    @Test
    fun theSourcesHaveNoCatalogueWhileOffAndGainAndLoseItWithTheSwitch() = runBlocking {
        val on = MutableStateFlow(false)
        val sources = sources(on)
        withTimeout(2_000) { while (!sources.ready.value) delay(10) }
        val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "v-1")
        assertTrue(sources.market.value.isEmpty())
        assertTrue(YtMusicSource.NAME !in sources.library.names.value)
        assertNull(sources.library.stream(song))
        assertEquals(0, made)
        on.value = true
        withTimeout(2_000) { while (sources.market.value.isEmpty()) delay(10) }
        assertEquals(listOf(YtMusicMarket.NAME), sources.market.value.map { it.name })
        withTimeout(2_000) { while (YtMusicSource.NAME !in sources.library.names.value) delay(10) }
        assertTrue(sources.library.passesOver(song))
        on.value = false
        withTimeout(2_000) { while (sources.market.value.isNotEmpty()) delay(10) }
        withTimeout(2_000) { while (YtMusicSource.NAME in sources.library.names.value) delay(10) }
        assertNull(sources.library.stream(song))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun switchedOnItAsksAndSwitchedOffAgainItIsGone() = runBlocking {
        val on = MutableStateFlow(false)
        val switch = CatalogueSwitch(on, scope, ::catalogue)
        on.value = true
        withTimeout(2_000) { while (switch.catalogues.value.isEmpty()) delay(10) }
        // Being made asks nothing; only a page asking does.
        assertEquals(0, server.requestCount)
        switch.catalogues.value.single().provider.music!!.newReleases(PageAsk())
        assertEquals(1, server.requestCount)
        val old = switch.catalogues.value.single()
        on.value = false
        withTimeout(2_000) { while (switch.catalogues.value.isNotEmpty()) delay(10) }
        // A screen or the player still holding the old catalogue gets nothing from the service.
        assertEquals(MarketResult.Refused(MarketTrouble.Unreachable), old.provider.music!!.picks(PageAsk()))
        assertNull(old.source.stream(MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "v-2")))
        assertEquals(1, made)
        assertEquals(1, server.requestCount)
    }

    // What the artist page builds from the catalogues for an artist of the phone's own music,
    // which knows nothing of artists: the catalogues' answers, and from them every section.
    private suspend fun artistPage(sources: Sources, lookups: ArtistLookups): CatalogueSide {
        val providers = sources.market.value.filter { it.artistLookup != null }
        val catalogue = CatalogueSide(providers.isNotEmpty(), lookups.find(sources.market.value, "Air"))
        val phone = SourceSide(knows = false, answered = true, info = null, trouble = null)
        ArtistFill.section(phone, catalogue, "no biography", { it.biography.ifBlank { null } }, { it.description.ifBlank { null } })
        ArtistFill.pictures(phone, catalogue)
        ArtistFill.backdrop(phone, catalogue)
        ArtistFill.albums(catalogue, emptyList())
        ArtistFill.songs(catalogue, emptyList())
        return catalogue
    }

    @Test
    fun switchedOffAnArtistPageAsksTheServiceNothing() = runBlocking {
        val on = MutableStateFlow(false)
        val sources = sources(on)
        withTimeout(2_000) { while (!sources.ready.value) delay(10) }
        val catalogue = artistPage(sources, ArtistLookups())
        assertEquals(false, catalogue.offered)
        assertEquals(Store.None, ArtistFill.albums(catalogue, emptyList()))
        delay(100)
        assertEquals(0, made)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun switchedOnAnArtistIsAskedAboutOncePerSession() = runBlocking {
        server.shutdown()
        server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(YtCanned.artistsFound("Air" to "UC-air")))
        server.enqueue(MockResponse().setBody(YtCanned.artistPage("Air")))
        val on = MutableStateFlow(true)
        val sources = sources(on)
        withTimeout(2_000) { while (sources.market.value.isEmpty()) delay(10) }
        val lookups = ArtistLookups()
        val catalogue = artistPage(sources, lookups)
        assertEquals(YtMusicMarket.NAME, catalogue.known.single().first.name)
        assertEquals(2, server.requestCount)
        // The page opened again, or now playing showing the artist, finds the answer kept.
        artistPage(sources, lookups)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun switchedOnAnUntaggedArtistIsNeverAskedAbout() = runBlocking {
        val on = MutableStateFlow(true)
        val sources = sources(on)
        withTimeout(2_000) { while (sources.market.value.isEmpty()) delay(10) }
        val lookups = ArtistLookups()
        // The catalogue is on and could answer, yet a name standing for no one is not sent.
        assertTrue(lookups.find(sources.market.value, LocalLibrary.UNKNOWN).isEmpty())
        assertTrue(lookups.find(sources.market.value, "[Unknown Artist]").isEmpty())
        delay(100)
        assertEquals(0, server.requestCount)
    }
}
