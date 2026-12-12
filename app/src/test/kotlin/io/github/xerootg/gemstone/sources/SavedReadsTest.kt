package io.github.xerootg.gemstone.sources

import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.Rating
import io.github.xerootg.gemstone.media.Shelf
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.SavedAnswers
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.gatedClient
import io.github.xerootg.gemstone.sources.immich.ImmichClient
import io.github.xerootg.gemstone.sources.immich.ImmichSource
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinAuth
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinCanned
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClient
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinClientInfo
import io.github.xerootg.gemstone.sources.jellyfin.JellyfinSource
import io.github.xerootg.gemstone.sources.jellyfin.PhoneCodecs
import io.github.xerootg.gemstone.sources.subsonic.Canned
import io.github.xerootg.gemstone.sources.subsonic.SubsonicAuth
import io.github.xerootg.gemstone.sources.subsonic.SubsonicClient
import io.github.xerootg.gemstone.sources.subsonic.SubsonicSource
import io.github.xerootg.gemstone.media.SourceAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/** A music server's lists shown from what was kept while it cannot be reached, through its source. */
class SavedReadsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val network = FakeNetwork()
    private val auth = SubsonicAuth.Token("owner", "abcdef", SubsonicAuth.tokenFor("hunter2", "abcdef"))
    private var now = 1_000_000L
    private lateinit var kept: SavedAnswers

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        kept = SavedAnswers(HashedFiles(folder.newFolder("answers"), SavedAnswers.LIMIT_BYTES)) { now }
    }

    @After
    fun stop() = server.shutdown()

    private fun source(client: okhttp3.OkHttpClient = gatedClient(network)) =
        SubsonicSource("subsonic-1", SubsonicClient(client, server.url("/"), auth, kept), {}) { now }

    private fun answer(body: String) = server.enqueue(MockResponse().setBody(body).setHeader("Content-Type", "application/json"))

    // A list shown from what was kept asks the server afterwards: its trouble, if any, comes then.
    private suspend fun troubled(access: StateFlow<SourceAccess>): SourceAccess = withTimeout(5_000) { access.first { it.trouble != null } }

    private suspend fun waitFor(what: () -> Boolean) = withTimeout(5_000) {
        while (!what()) kotlinx.coroutines.delay(10)
    }

    @Test
    fun withNoNetworkTheListShowsAtOnceFromWhatWasKeptAndSaysHowOld() = runBlocking {
        answer(Canned.artists)
        assertEquals(listOf("Air", "Björk"), source().artists().map { it.name })
        now += 2 * 3_600_000L
        network.reach.value = Reach.None
        val offline = source()
        assertEquals(listOf("Air", "Björk"), offline.artists().map { it.name })
        val access = troubled(offline.access)
        // Nothing went out for it.
        assertEquals(1, server.requestCount)
        assertEquals(SourceTrouble.Offline, access.trouble)
        assertEquals(1_000_000L, access.keptAt)
        assertEquals("offline · showing what was saved 2 h ago", troubleLine(access.trouble!!, access.keptAt, now))
    }

    @Test
    fun aServerThatDoesNotAnswerInTimeHasItsListShownFromWhatWasKept() = runBlocking {
        answer(Canned.artists)
        assertEquals(2, source().artists().size)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val quick = gatedClient(network).newBuilder().callTimeout(1, TimeUnit.SECONDS).build()
        val down = source(quick)
        assertEquals(listOf("Air", "Björk"), down.artists().map { it.name })
        assertEquals(SourceTrouble.Unreachable, troubled(down.access).trouble)
        // While calls fail at once, what is kept answers and nothing else goes out.
        val before = server.requestCount
        assertEquals(2, down.artists().size)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun backOnlineTheServerIsAskedAgainAndTheTroubleEnds() = runBlocking {
        answer(Canned.artists)
        source().artists()
        network.reach.value = Reach.None
        val shown = source()
        shown.artists()
        assertEquals(SourceTrouble.Offline, troubled(shown.access).trouble)
        network.reach.value = Reach.Internet
        answer(Canned.artists)
        // What the app does when the network comes back.
        shown.retry()
        assertEquals(2, shown.artists().size)
        waitFor { server.requestCount == 2 }
        assertNull(shown.access.value.trouble)
        assertNull(shown.access.value.keptAt)
    }

    @Test
    fun withNothingKeptOfflineSaysSoInsteadOfShowingAnything() = runBlocking {
        network.reach.value = Reach.None
        val offline = source()
        assertTrue(offline.artists().isEmpty())
        assertEquals(SourceTrouble.Offline, offline.access.value.trouble)
        assertNull(offline.access.value.keptAt)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aChangeIsNeverAnsweredFromWhatWasKept() = runBlocking {
        network.reach.value = Reach.None
        val offline = source()
        // A rating is a change: offline it fails, saying why, so it can wait to be sent.
        assertEquals(SourceTrouble.Offline, offline.rate(MediaId("subsonic-1", MediaId.Kind.Track, "s-1"), Rating.Liked))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun whatIsKeptHoldsNoSignIn() = runBlocking {
        answer(Canned.artists)
        source().artists()
        val files = folder.root.walkTopDown().filter { it.isFile }.toList()
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val text = file.readText()
            assertFalse(text.contains("abcdef"))
            assertFalse(text.contains(SubsonicAuth.tokenFor("hunter2", "abcdef")))
            assertFalse(file.name.contains("getArtists"))
        }
    }

    @Test
    fun aFilmServersPagesShowFromWhatWasKeptOffline() = runBlocking {
        val auth = JellyfinAuth("u-1", "tok-123", "dev-1")
        fun films() = JellyfinSource(
            "jellyfin-1",
            JellyfinClient(gatedClient(network), server.url("/"), JellyfinClientInfo("1.2.3", "Test Phone"), "dev-1", auth, kept),
            { PhoneCodecs(emptyMap(), emptySet()) },
            {},
        ) { now }
        answer(JellyfinCanned.films("Alien", "Brazil"))
        assertEquals(2, films().videoPage(Shelf.Films, 0, 2).size)
        network.reach.value = Reach.None
        val offline = films()
        assertEquals(listOf("Alien", "Brazil"), offline.videoPage(Shelf.Films, 0, 2).map { it.title })
        assertEquals(SourceTrouble.Offline, troubled(offline.access).trouble)
        assertEquals(1, server.requestCount)
        // The token goes in a header, never into what is kept.
        assertFalse(folder.root.walkTopDown().filter { it.isFile }.any { it.readText().contains("tok-123") })
    }

    @Test
    fun picturesAlbumsShowFromWhatWasKeptOffline() = runBlocking {
        fun pictures() = ImmichSource("immich-1", ImmichClient(gatedClient(network), server.url("/"), "key-123", kept)) { now }
        answer("""[{"id":"a-1","albumName":"Beach","albumThumbnailAssetId":null,"assetCount":3}]""")
        assertEquals(listOf("Beach"), pictures().albums().map { it.name })
        network.reach.value = Reach.None
        val offline = pictures()
        assertEquals(listOf("Beach"), offline.albums().map { it.name })
        assertEquals(SourceTrouble.Offline, troubled(offline.access).trouble)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aServerThatStallsDoesNotHoldUpTheKeptListAfterARestart() = runBlocking {
        answer(Canned.artists)
        source().artists()
        // The app started again; the server takes the connection and never answers.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val slow = gatedClient(network).newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
        val restarted = source(slow)
        val began = System.nanoTime()
        assertEquals(listOf("Air", "Björk"), restarted.artists().map { it.name })
        // Shown from what was kept without waiting on the server at all.
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        // The server's silence is found out afterwards, and said.
        assertEquals(SourceTrouble.Unreachable, troubled(restarted.access).trouble)
    }

    @Test
    fun aChangedAnswerFromTheServerReplacesTheKeptOneOnce() = runBlocking {
        answer(Canned.artists)
        source().artists()
        val restarted = source()
        val before = restarted.revision.value
        server.enqueue(MockResponse().setBody(Canned.artists.replace("Björk", "Bonobo")).setHeader("Content-Type", "application/json"))
        // What was kept shows first; the server's answer comes after and has the screens ask again.
        assertEquals(listOf("Air", "Björk"), restarted.artists().map { it.name })
        withTimeout(5_000) { restarted.revision.first { it > before } }
        assertEquals(listOf("Air", "Bonobo"), restarted.artists().map { it.name })
        // Asked again at once, the answer just fetched is not fetched a second time.
        assertEquals(2, server.requestCount)
        assertNull(restarted.access.value.trouble)
    }

    @Test
    fun aRefreshTurnedDownSaysWhyAndStopsShowingTheSavedList() = runBlocking {
        answer(Canned.artists)
        source().artists()
        val restarted = source()
        server.enqueue(MockResponse().setResponseCode(401))
        // Shown at once from what was saved; the refresh is turned down.
        assertEquals(2, restarted.artists().size)
        val access = troubled(restarted.access)
        // Not "unreachable", and not over a saved list: the sign-in was refused.
        assertEquals(SourceTrouble.WrongSignIn, access.trouble)
        assertNull(access.keptAt)
        assertTrue(restarted.artists().isEmpty())
    }

    @Test
    fun aRefreshTurnedDownStopsEveryOtherListBeingShownFromWhatWasSaved() = runBlocking {
        answer(Canned.artists)
        answer(Canned.genres)
        source().artists()
        source().genres()
        val restarted = source()
        // The genres show from what was saved and the server agrees.
        answer(Canned.genres)
        assertEquals(2, restarted.genres().size)
        waitFor { server.requestCount == 3 }
        // Then the artists' refresh is turned down.
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(2, restarted.artists().size)
        assertEquals(SourceTrouble.WrongSignIn, troubled(restarted.access).trouble)
        // The genres are not given from what was kept in memory before the refusal.
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(restarted.genres().isEmpty())
    }

    @Test
    fun aRefreshWhoseAnswerCannotBeReadIsNamedAsSuch() = runBlocking {
        answer(Canned.artists)
        source().artists()
        val restarted = source()
        answer("this is not the api")
        assertEquals(2, restarted.artists().size)
        val access = troubled(restarted.access)
        assertEquals(SourceTrouble.Failed, access.trouble)
        assertNull(access.keptAt)
        // The bad answer never replaced the good one saved.
        network.reach.value = Reach.None
        assertEquals(2, source().artists().size)
    }

    @Test
    fun anAnswerOnItsWayWhenEverythingIsLetGoIsNeverSaved() = runBlocking {
        server.enqueue(MockResponse().setBody(Canned.artists).setHeader("Content-Type", "application/json").setBodyDelay(300, TimeUnit.MILLISECONDS))
        val reading = async(Dispatchers.IO) { source().artists() }
        server.takeRequest(1, TimeUnit.SECONDS)
        // The account is let go while its answer is on its way.
        kept.clear()
        assertEquals(2, reading.await().size)
        assertTrue(folder.root.walkTopDown().none { it.isFile })
    }
}
