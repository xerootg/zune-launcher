package io.github.xerootg.gemstone.sources.audiobookshelf

import io.github.xerootg.gemstone.backup.MapBlobs
import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.media.MediaId
import io.github.xerootg.gemstone.media.PlayReport
import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Identity
import io.github.xerootg.gemstone.net.Outbox
import io.github.xerootg.gemstone.net.Outboxes
import io.github.xerootg.gemstone.sources.feeds.Blobs
import io.github.xerootg.gemstone.net.gatedClient
import io.github.xerootg.gemstone.net.SavedAnswers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Where books and episodes were left, and their lists, while the server cannot be reached. */
class AbsOfflineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val network = FakeNetwork()
    private val blobs = MapBlobs()
    private val places = Outboxes(blobs, "places", WaitingPlace.serializer()).of(Identity("https://books.example/", "owner", "abs-1"))
    @Volatile
    private var now = 1_000_000L

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() = server.shutdown()

    // A gate that lets a server that just failed be asked again at once, as the app's does once the network is back.
    private val gate = Gate(network, restMs = 0)

    private fun source(kept: SavedAnswers? = null, address: HttpUrl = server.url("/"), box: Outbox<WaitingPlace> = places) = AudiobookshelfSource(
        "abs-1",
        AbsClient(gatedClient(network, gate), address, AbsAuth("acc-1", "ref-1", "dev-1"), {}, kept) { now },
        AbsDevice("1.2.3", "Test Phone"),
        {},
        box,
    ) { now }

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body).setHeader("Content-Type", "application/json"))

    private val episode = MediaId("abs-1", MediaId.Kind.Episode, "li-p0/ep-2")

    @Test
    fun aPlaceLeftOfflineWaitsAndIsWrittenOnceWhenBack() = runBlocking {
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        assertEquals(0, server.requestCount)
        assertEquals(700_000L, places.waiting().single().value.positionMs)

        network.reach.value = Reach.Internet
        // The server has no place of its own for it yet.
        answer("Not found", 404)
        answer("{}")
        source.sendPlaces()?.join()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        val written = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PATCH", written.method)
        assertEquals("/api/me/progress/li-p0/ep-2", written.requestUrl!!.encodedPath)
        assertEquals(700.0, Json.parseToJsonElement(written.body.readUtf8()).jsonObject["currentTime"]!!.jsonPrimitive.double, 0.001)
        assertTrue(places.waiting().isEmpty())
        source.sendPlaces()?.join()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aPlaceTheServerMissedWhileThePhoneStayedOnlineIsWrittenOnceItAnswersAgain() = runBlocking {
        val address = server.url("/")
        // The server restarting: nothing listens on its port, while the phone's network is fine.
        server.shutdown()
        val source = source(address = address)
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        assertEquals(700_000L, places.waiting().single().value.positionMs)

        server = MockWebServer().apply { start(address.port) }
        answer("Not found", 404)
        answer("{}")
        // As the app offers what waited now and then while the phone stays online.
        source.sendWaiting()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertEquals("PATCH", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        source.sendPlaces()?.join()
        assertTrue(places.waiting().isEmpty())
        source.sendWaiting()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aNewerPlaceReportedWhileAnOlderOneIsWrittenIsStillWrittenAfterIt() = runBlocking {
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 100_000, paused = true))
        network.reach.value = Reach.Internet
        val patching = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val written = java.util.Collections.synchronizedList(ArrayList<Double>())
        val noted = java.util.concurrent.atomic.AtomicLong()
        val gets = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.method) {
                "PATCH" -> {
                    written += Json.parseToJsonElement(request.body.readUtf8()).jsonObject["currentTime"]!!.jsonPrimitive.double
                    if (written.size == 1) {
                        patching.complete(Unit)
                        release.await(5, TimeUnit.SECONDS)
                        // The server notes this write as it takes it.
                        noted.set(now)
                    }
                    MockResponse().setBody("{}")
                }
                // Nothing there at first; then the note of the write just made.
                else -> if (gets.getAndIncrement() == 0) MockResponse().setResponseCode(404) else MockResponse().setBody("""{"lastUpdate":${noted.get()}}""")
            }
        }
        val round = source.sendPlaces()!!
        withTimeout(5_000) { patching.await() }
        // While the older place is being written, a newer one is reported for the same episode.
        now += 5_000
        val reporting = launch(Dispatchers.IO) { source.report(episode, PlayReport(PlayReport.Stage.Progress, 200_000, paused = true)) }
        withTimeout(5_000) { while (places.entries.value.none { it.value.positionMs == 200_000L }) delay(10) }
        now += 1_000
        release.countDown()
        round.join()
        reporting.join()
        // The server's later note is this app's own write of the older place: the newer one still goes.
        withTimeout(5_000) { while (written.size < 2) delay(10) }
        assertEquals(listOf(100.0, 200.0), written.toList())
        assertTrue(places.waiting().isEmpty())
    }

    @Test
    fun aNewerPlaceStillGoesAfterAnOlderWriteWhoseAnswerWasLostAndARestart() = runBlocking {
        val written = java.util.Collections.synchronizedList(ArrayList<Double>())
        val noted = java.util.concurrent.atomic.AtomicLong()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.method) {
                "PATCH" -> {
                    val place = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["currentTime"]!!.jsonPrimitive.double
                    written += place
                    // The first place is taken, and noted, but no answer to it ever comes back,
                    // however often it is sent.
                    if (place == 100.0) {
                        if (noted.get() == 0L) noted.set(now)
                        MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    } else {
                        MockResponse().setBody("{}")
                    }
                }
                else -> if (written.isEmpty()) MockResponse().setResponseCode(404) else MockResponse().setBody("""{"lastUpdate":${noted.get() + 60_000},"currentTime":${written.first()}}""")
            }
        }
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 100_000, paused = true))
        network.reach.value = Reach.Internet
        source.sendPlaces()?.join()
        assertEquals(100.0, written.first(), 0.001)
        // A newer place is reported offline, then the app starts again.
        now += 5_000
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 200_000, paused = true))
        network.reach.value = Reach.Internet
        val restarted = Outboxes(blobs, "places", WaitingPlace.serializer()).of(Identity("https://books.example/", "owner", "abs-1"))
        source(box = restarted).sendPlaces()?.join()
        // The server's later note is that older write, not a place heard elsewhere: the newer one goes.
        assertEquals(200.0, written.last(), 0.001)
        assertTrue(restarted.waiting().isEmpty())
    }

    @Test
    fun aLaterPlaceTheServerHeardElsewhereIsNotWrittenOver() = runBlocking {
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        network.reach.value = Reach.Internet
        answer("""{"lastUpdate":${now + 60_000},"currentTime":900}""")
        source.sendPlaces()?.join()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertTrue(places.waiting().isEmpty())
    }

    @Test
    fun theBooksAreListedFromWhatWasKeptWithTheirPlacesButNoTokenIsKept() = runBlocking {
        val kept = SavedAnswers(HashedFiles(folder.newFolder("answers"), SavedAnswers.LIMIT_BYTES)) { now }
        val withTokens = AbsCanned.authorize.replace(""""username":"owner",""", """"username":"owner","token":"secret-token","accessToken":"secret-access",""")
        answer(withTokens)
        answer(AbsCanned.libraries)
        answer(AbsCanned.books("Dune", "The Hobbit"))
        assertEquals(2, source(kept).bookPage(0, 2).size)
        for (file in folder.root.walkTopDown().filter { it.isFile }) {
            assertFalse(file.readText().contains("secret"))
        }

        network.reach.value = Reach.None
        val offline = source(kept)
        val books = offline.bookPage(0, 2)
        assertEquals(listOf("Dune", "The Hobbit"), books.map { it.title })
        // Shown at once from what was kept; the server is asked afterwards, and that says offline.
        assertEquals(SourceTrouble.Offline, withTimeout(5_000) { offline.access.first { it.trouble != null } }.trouble)
        assertEquals(3, server.requestCount)
    }

    // The server's answer about a place, its clock reading [serverNow] as it answers.
    private fun heard(lastUpdate: Long, serverNow: Long) = server.enqueue(
        MockResponse().setBody("""{"lastUpdate":$lastUpdate,"currentTime":900}""").setHeader("Content-Type", "application/json")
            .setHeader("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(serverNow).atOffset(ZoneOffset.UTC))),
    )

    @Test
    fun aServerClockBehindThePhonesStillKeepsALaterPlaceHeardElsewhere() = runBlocking {
        now = 1_800_000_000_000L
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        val left = now
        now += 60_000
        network.reach.value = Reach.Internet
        // The server's clock is an hour behind; another device told it a place half a minute after this one was left.
        heard(lastUpdate = left - 3_600_000 + 30_000, serverNow = now - 3_600_000)
        source.sendPlaces()?.join()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
        assertTrue(places.waiting().isEmpty())
    }

    @Test
    fun aServerClockAheadOfThePhonesDoesNotLetAnOlderPlaceWin() = runBlocking {
        now = 1_800_000_000_000L
        val source = source()
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        val left = now
        now += 60_000
        network.reach.value = Reach.Internet
        // The server's clock is an hour ahead; the place it holds was told half a minute before this one was left.
        heard(lastUpdate = left + 3_600_000 - 30_000, serverNow = now + 3_600_000)
        answer("{}")
        source.sendPlaces()?.join()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertEquals("PATCH", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertTrue(places.waiting().isEmpty())
    }

    @Test
    fun aPlaceReportedWhilePlayingIsNeverWrittenOverByAnOlderOneWaiting() = runBlocking {
        val requests = java.util.Collections.synchronizedList(ArrayList<String>())
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val body = request.body.readUtf8()
                val place = runCatching { Json.parseToJsonElement(body).jsonObject["currentTime"]!!.jsonPrimitive.double.toInt() }.getOrNull()
                requests += "${request.method} $path${place?.let { " $it" }.orEmpty()}"
                return when {
                    path.endsWith("/play/ep-2") -> MockResponse().setBody(AbsCanned.episodeSession).setHeader("Content-Type", "application/json")
                    request.method == "GET" -> {
                        // The replay's check is held until the test lets it go.
                        release.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(404)
                    }
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        val source = source()
        source.stream(episode)
        source.report(episode, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        // A report the server could not be reached for waits on the phone.
        network.reach.value = Reach.None
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        assertEquals(700_000L, places.waiting().single().value.positionMs)
        network.reach.value = Reach.Internet
        // The replay starts and checks the server; playing on reports a newer place meanwhile.
        val replay = source.sendPlaces()!!
        waitUntil { requests.any { it.startsWith("GET") } }
        val live = launch(Dispatchers.IO) { source.report(episode, PlayReport(PlayReport.Stage.Progress, 800_000, paused = false)) }
        delay(300)
        // The live report waits its turn behind the replay; nothing lands between the replay's check and its write.
        assertTrue(requests.none { it.contains("/sync") && it.endsWith("800") })
        release.countDown()
        replay.join()
        live.join()
        val writes = requests.filter { it.startsWith("PATCH") || it.contains("/sync") }
        assertEquals(listOf("PATCH /api/me/progress/li-p0/ep-2 700", "POST /api/session/play-2/sync 800"), writes.takeLast(2))
        assertTrue(places.waiting().isEmpty())
    }

    @Test
    fun aPlaceThatWaitsIsStampedWhenItWasReportedNotWhenItsReportFailed() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                if (path.endsWith("/play/ep-2")) return MockResponse().setBody(AbsCanned.episodeSession).setHeader("Content-Type", "application/json")
                if (!path.contains("/session/")) return MockResponse().setBody("{}")
                // The report takes a minute to fail, and another device may tell the server a place meanwhile.
                now += 60_000
                return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        val source = source()
        source.stream(episode)
        source.report(episode, PlayReport(PlayReport.Stage.Started, 0, paused = false))
        val reported = now
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        val waiting = places.waiting().single().value
        assertEquals(700_000L, waiting.positionMs)
        assertEquals(reported, waiting.at)
    }

    @Test
    fun aPlaceThePhoneCannotWriteDownIsNeverSentAroundTheOutbox() = runBlocking {
        var full = false
        val filling = object : Blobs by blobs {
            override fun write(name: String, text: String?) = if (full) throw java.io.IOException("no space") else blobs.write(name, text)
        }
        val box = Outboxes(filling, "places", WaitingPlace.serializer()).of(Identity("https://books.example/", "owner", "abs-1"))
        val source = source(box = box)
        full = true
        // No session for it, so the place would go straight to the owner's progress.
        source.report(episode, PlayReport(PlayReport.Stage.Progress, 700_000, paused = true))
        assertEquals(0, server.requestCount)
        assertTrue(box.waiting().isEmpty())
    }

    private suspend fun waitUntil(what: () -> Boolean) = withTimeout(5_000) {
        while (!what()) delay(10)
    }
}
