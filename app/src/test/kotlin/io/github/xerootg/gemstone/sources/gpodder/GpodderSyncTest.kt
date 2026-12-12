package io.github.xerootg.gemstone.sources.gpodder

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.gatedClient
import io.github.xerootg.gemstone.sources.feeds.Feed
import io.github.xerootg.gemstone.sources.feeds.FeedEpisode
import io.github.xerootg.gemstone.sources.feeds.FeedStore
import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import io.github.xerootg.gemstone.sources.feeds.PlayState
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GpodderSyncTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private var now = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    private val state = MemoryBlobs()
    private val store = FeedStore(state, MemoryBlobs()) { now }
    private val fresh = ArrayList<String>()

    private val showA = "https://a.example/feed"
    private val episode = FeedEpisode("https://a.example/1.mp3", "One", guid = "g1", durationMs = 200_000)

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        store.subscribe(showA, Feed("A", episodes = listOf(episode)), null, null)
        store.beginSync("gpodder-1/phone")
    }

    @After
    fun stop() = server.shutdown()

    private fun sync() = GpodderSync(GpodderClient(http, server.url("/"), "ann", "pw", "phone"), store, "gpodder-1/phone", "Phone") { fresh += it }

    private fun answer(body: String = "", code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    private fun introductions() {
        answer()
        answer()
    }

    @Test
    fun aRoundHearsTheServerThenSendsWhatChangedHere() = runBlocking {
        store.setPlay(showA, episode, PlayState(60_000, 200_000, false, now), startedMs = 10_000, save = true)
        introductions()
        answer("""{"add":["https://b.example/feed"],"remove":[],"timestamp":10}""")
        answer("""{"timestamp":11,"update_urls":[["https://a.example/feed","https://a.example/feed/"]]}""")
        answer("""{"actions":[],"timestamp":20}""")
        answer("""{"timestamp":21,"update_urls":[]}""")
        sync().run()

        server.takeRequest()
        server.takeRequest()
        assertEquals("/api/2/subscriptions/ann/phone.json?since=0", server.takeRequest().path)
        val sent = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(listOf(showA), sent["add"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("/api/2/episodes/ann.json?since=0&aggregated=true", server.takeRequest().path)
        val play = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonArray.single().jsonObject
        assertEquals("play", play["action"]!!.jsonPrimitive.content)
        assertEquals(episode.url, play["episode"]!!.jsonPrimitive.content)
        // Subscriptions went up first and the server cleaned the show's address: the play names it that way.
        assertEquals("https://a.example/feed/", play["podcast"]!!.jsonPrimitive.content)
        assertEquals("phone", play["device"]!!.jsonPrimitive.content)
        assertEquals("g1", play["guid"]!!.jsonPrimitive.content)
        assertEquals(10L, play["started"]!!.jsonPrimitive.long)
        assertEquals(60L, play["position"]!!.jsonPrimitive.long)
        assertEquals(200L, play["total"]!!.jsonPrimitive.long)
        assertEquals("2026-01-01T00:00:00", play["timestamp"]!!.jsonPrimitive.content)

        // The new feed is subscribed to and read; the cleaned address replaces the old one.
        assertEquals(listOf("https://b.example/feed"), fresh)
        assertEquals(setOf("https://a.example/feed/", "https://b.example/feed"), store.subscriptions().map { it.url }.toSet())
        // The renamed show keeps its episodes and still answers to ids made under its old address.
        assertEquals("https://a.example/feed/", store.subscription(FeedStore.keyOf(showA))?.url)
        assertEquals(1, store.feed("https://a.example/feed/")?.episodes?.size)
        val after = store.sync()
        // The upload's own timestamp is not where to ask from next; the last word heard is.
        assertEquals(10L, after.subscriptionsSince)
        assertEquals(20L, after.actionsSince)
        assertTrue(after.added.isEmpty())
        assertTrue(after.plays.isEmpty())
    }

    @Test
    fun playsFromOtherAppsAreTakenWhenNewerAndNewPutsAnEpisodeBack() = runBlocking {
        store.setPlay(showA, episode, PlayState(5_000, 200_000, false, now), startedMs = 0, save = true)
        store.playsSent(store.pendingPlays())
        store.subscriptionsSent(store.sync().added, emptySet(), emptyMap())
        introductions()
        answer("""{"add":[],"remove":[],"timestamp":6}""")
        answer(
            """{"actions":[
                {"podcast":"$showA","episode":"${episode.url}","action":"play","timestamp":"2026-01-01T01:00:00","position":120.5,"total":200},
                {"podcast":"$showA","episode":"https://a.example/2.mp3","action":"play","timestamp":"2025-12-31T00:00:00","position":200,"total":200},
                {"podcast":"$showA","episode":"https://a.example/3.mp3","action":"download"}
            ],"timestamp":30}""",
        )
        // One sync for every round, as the account keeps: only the first signs in.
        val rounds = sync()
        rounds.run()
        assertEquals(120_500L, store.play(episode.url)!!.positionMs)
        assertFalse(store.play(episode.url)!!.finished)
        assertTrue(store.play("https://a.example/2.mp3")!!.finished)
        assertNull(store.play("https://a.example/3.mp3"))

        // An older word from the server is passed over; "new" makes it unheard again.
        answer("""{"add":[],"remove":[],"timestamp":7}""")
        answer("""{"actions":[{"podcast":"$showA","episode":"${episode.url}","action":"play","timestamp":"2025-01-01T00:00:00","position":1,"total":200}],"timestamp":31}""")
        rounds.run()
        assertEquals(120_500L, store.play(episode.url)!!.positionMs)
        answer("""{"add":[],"remove":[],"timestamp":8}""")
        answer("""{"actions":[{"podcast":"$showA","episode":"${episode.url}","action":"new","timestamp":"2026-02-01T00:00:00"}],"timestamp":32}""")
        rounds.run()
        assertEquals(0L, store.play(episode.url)!!.positionMs)
        assertFalse(store.play(episode.url)!!.finished)
        // And an older play heard after it does not undo it.
        answer("""{"add":[],"remove":[],"timestamp":9}""")
        answer("""{"actions":[{"podcast":"$showA","episode":"${episode.url}","action":"play","timestamp":"2026-01-15T00:00:00","position":50,"total":200}],"timestamp":33}""")
        rounds.run()
        assertEquals(0L, store.play(episode.url)!!.positionMs)
    }

    @Test
    fun aRoundsEpisodeActionsAreTakenInOneWriteAndOnlyForShowsSubscribedTo() = runBlocking {
        store.subscriptionsSent(store.sync().added, emptySet(), emptyMap())
        introductions()
        answer("""{"add":[],"remove":[],"timestamp":6}""")
        val plays = (1..300).joinToString(",") {
            """{"podcast":"$showA","episode":"https://a.example/$it.mp3","action":"play","timestamp":"2026-01-01T01:00:00","position":$it,"total":400}"""
        }
        val elsewhere = """{"podcast":"https://gone.example/feed","episode":"https://gone.example/1.mp3","action":"play","timestamp":"2026-01-01T01:00:00","position":5,"total":400}"""
        answer("""{"actions":[$plays,$elsewhere],"timestamp":30}""")
        val revision = store.revision.value
        val writes = state.writes
        sync().run()
        assertEquals(300L * 1000, store.play("https://a.example/300.mp3")!!.positionMs)
        assertNull(store.play("https://gone.example/1.mp3"))
        // The subscriptions' timestamp, the plays, the actions' timestamp: three writes, not three hundred.
        assertTrue("${state.writes - writes} writes", state.writes - writes <= 3)
        assertEquals(revision + 1, store.revision.value)
    }

    @Test
    fun aChangeMadeHereWinsOverTheServersOlderOne() = runBlocking {
        store.unsubscribe(showA)
        introductions()
        answer("""{"add":["$showA"],"remove":[],"timestamp":3}""")
        answer("""{"timestamp":4,"update_urls":[]}""")
        answer("""{"actions":[],"timestamp":1}""")
        sync().run()
        assertTrue(store.subscriptions().isEmpty())
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        val sent = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(listOf(showA), sent["remove"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun aRemovalFromTheServerUnsubscribesHere() = runBlocking {
        store.subscriptionsSent(store.sync().added, emptySet(), emptyMap())
        introductions()
        answer("""{"add":[],"remove":["$showA"],"timestamp":9}""")
        answer("""{"actions":[],"timestamp":1}""")
        sync().run()
        assertTrue(store.subscriptions().isEmpty())
        assertTrue(store.sync().removed.isEmpty())
    }

    @Test
    fun onlyWebAddressesFromTheServerAreSubscribedTo() {
        val fresh = store.remoteSubscriptions(listOf("ftp://c.example/feed", "not an address", " ", "https://c.example/feed"), emptyList(), 5)
        assertEquals(listOf("https://c.example/feed"), fresh)
        assertEquals(setOf(showA, "https://c.example/feed"), store.subscriptions().map { it.url }.toSet())
    }

    @Test
    fun aDeadServerLosesNothingWaiting() {
        store.setPlay(showA, episode, PlayState(60_000, 200_000, false, now), startedMs = 0, save = true)
        server.shutdown()
        val failure = assertThrows(GpodderException::class.java) { runBlocking { sync().run() } }
        assertEquals(SourceTrouble.Unreachable, failure.trouble)
        assertEquals(setOf(showA), store.sync().added)
        assertEquals(1, store.pendingPlays().size)
        assertEquals(0L, store.sync().subscriptionsSince)
    }

    @Test
    fun withNoNetworkTheRoundFailsAtOnceAsOfflineLosingNothing() {
        store.setPlay(showA, episode, PlayState(60_000, 200_000, false, now), startedMs = 0, save = true)
        val offline = GpodderSync(GpodderClient(gatedClient(FakeNetwork(Reach.None)), server.url("/"), "ann", "pw", "phone"), store, "gpodder-1/phone", "Phone") { fresh += it }
        val failure = assertThrows(GpodderException::class.java) { runBlocking { offline.run() } }
        assertEquals(SourceTrouble.Offline, failure.trouble)
        assertEquals(0, server.requestCount)
        assertEquals(setOf(showA), store.sync().added)
        assertEquals(1, store.pendingPlays().size)
    }

    @Test
    fun anErrorOrARefusedPasswordStopsTheRoundAndSaysWhich() {
        introductions()
        answer("boom", code = 500)
        assertEquals(SourceTrouble.Failed, assertThrows(GpodderException::class.java) { runBlocking { sync().run() } }.trouble)
        answer(code = 401)
        assertEquals(SourceTrouble.WrongSignIn, assertThrows(GpodderException::class.java) { runBlocking { sync().run() } }.trouble)
        assertEquals(setOf(showA), store.sync().added)
    }

    @Test
    fun anotherAccountStartsOverAndSigningOutForgetsWhatWaited() {
        store.beginSync("gpodder-2/phone")
        assertEquals(setOf(showA), store.sync().added)
        store.endSync("gpodder-2/phone")
        assertNull(store.sync().account)
        store.unsubscribe(showA)
        assertTrue(store.sync().removed.isEmpty())
    }

    @Test
    fun receivedPlaysAndTimesReadAsTheApiWritesThem() {
        assertNull(GpodderSync.playOf(ActionIn(action = "play"), 0))
        val heard = GpodderSync.playOf(ActionIn(action = "play", position = 198.0, total = 200.0), 5)!!
        assertTrue(heard.finished)
        assertEquals(PlayState(198_000, 200_000, true, 5), heard)
        assertEquals("1970-01-01T00:00:01", GpodderSync.timestampOf(1_500))
    }
}
