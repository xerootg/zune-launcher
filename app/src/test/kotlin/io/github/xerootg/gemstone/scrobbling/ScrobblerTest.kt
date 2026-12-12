package io.github.xerootg.gemstone.scrobbling

import io.github.xerootg.gemstone.sources.feeds.MemoryBlobs
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrobblerTest {
    private val server = MockWebServer().apply { start() }
    private val blobs = MemoryBlobs()
    private val settings = signedInSettings(server)
    private val queue = listenQueue(blobs) { settings.signedIn.value }

    @After
    fun stop() = server.shutdown()

    // Plays [item] for [seconds] as one play, looked at every second, in a scope the test waits on.
    private fun play(item: PlayedItem?, seconds: Int = 150) = runBlocking {
        repeat(4) { server.enqueue(MockResponse().setBody("""{"status":"ok"}""")) }
        val scrobbler = Scrobbler(settings, sender(settings, queue), this)
        var now = 0L
        repeat(seconds + 1) {
            scrobbler.look(item, 1, playing = true, paused = false, nowMs = now, wallMs = 1_700_000_000_000 + now)
            now += 1000
        }
    }

    private fun assertNothingAtAll() {
        assertEquals(0, server.requestCount)
        assertEquals(0, queue.count.value)
        assertTrue(blobs.texts.isEmpty())
    }

    @Test
    fun aReportedSongAnnouncesThenCountsOnce() {
        play(song())
        assertEquals(2, server.requestCount)
        val types = List(2) { Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["listen_type"]!!.jsonPrimitive.content }
        // Both go out at once here, as the test's clock runs the whole song in an instant, so in either order.
        assertEquals(listOf("playing_now", "single"), types.sorted())
        assertEquals(0, queue.count.value)
    }

    @Test
    fun aSourceSwitchedOffReportsNothing() {
        settings.choose(ScrobbleSettings.musicKey("subsonic-1"), false)
        play(song(source = "subsonic-1"))
        assertNothingAtAll()
    }

    @Test
    fun podcastsAndAudiobooksAreOffUntilChosen() {
        play(song(source = "feeds", kind = Reported.Podcast))
        play(song(source = "abs-1", kind = Reported.Audiobook))
        assertNothingAtAll()
        settings.choose(ScrobbleSettings.PODCASTS, true)
        play(song(source = "feeds", kind = Reported.Podcast))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun theMasterChoiceOffReportsNothingAndKeepsTheToken() {
        settings.chooseOn(false)
        play(song())
        assertNothingAtAll()
        assertEquals("tok", settings.token())
    }

    @Test
    fun withoutATokenNothingIsKept() {
        settings.forget()
        play(song())
        assertNothingAtAll()
    }

    @Test
    fun aSongByAPlaceholderArtistReportsNothing() {
        play(PlayedItem("local", Reported.Music, "song", "unknown", "album", 200_000))
        play(PlayedItem("subsonic-1", Reported.Music, "song", "[Unknown Artist]", null, 200_000))
        assertNothingAtAll()
    }

    @Test
    fun videosAndNothingPlayingReportNothing() {
        // The service gives no item for a video.
        play(null)
        assertNothingAtAll()
    }

    @Test
    fun aSongSwitchedOffMidwayIsNotCounted() {
        runBlocking {
            repeat(2) { server.enqueue(MockResponse().setBody("""{"status":"ok"}""")) }
            val scrobbler = Scrobbler(settings, sender(settings, queue), this)
            var now = 0L
            fun tick() {
                scrobbler.look(song(), 1, true, false, now, 1_700_000_000_000 + now)
                now += 1000
            }
            repeat(60) { tick() }
            // A minute went by: the announcement made at the start has had its turn.
            yield()
            settings.choose(ScrobbleSettings.musicKey("local"), false)
            repeat(100) { tick() }
        }
        // Only the announcement went out; the song was never counted.
        assertEquals(1, server.requestCount)
        assertEquals(0, queue.count.value)
    }

    @Test
    fun goingBackToTheStartAfterCountingIsANewPlay() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
        val scrobbler = Scrobbler(settings, sender(settings, queue), this)
        // Not yet counted: the time heard so far is kept.
        scrobbler.look(song(), 1, true, false, 0, 1_700_000_000_000)
        assertFalse(scrobbler.startsAgain(1, 0))
        // Counted at 100 seconds of a 200-second song.
        scrobbler.look(song(), 1, true, false, 110_000, 1_700_000_110_000)
        assertTrue(scrobbler.startsAgain(1, 0))
        // A seek elsewhere in the song is not a new start.
        assertFalse(scrobbler.startsAgain(1, 30_000))
    }

    @Test
    fun aPlayThatCountedNeverCountsAgainAfterItsSourceComesBack() {
        runBlocking {
            repeat(4) { server.enqueue(MockResponse().setBody("""{"status":"ok"}""")) }
            val scrobbler = Scrobbler(settings, sender(settings, queue), this)
            var now = 0L
            fun tick(seconds: Int) = repeat(seconds) {
                scrobbler.look(song(), 1, true, false, now, 1_700_000_000_000 + now)
                now += 1000
            }
            // Counted at 100 seconds of a 200-second song.
            tick(110)
            settings.choose(ScrobbleSettings.musicKey("local"), false)
            tick(5)
            settings.choose(ScrobbleSettings.musicKey("local"), true)
            // The same play heard past half again.
            tick(110)
        }
        val types = List(server.requestCount) { Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["listen_type"]!!.jsonPrimitive.content }
        assertEquals(1, types.count { it == "single" })
    }
}
