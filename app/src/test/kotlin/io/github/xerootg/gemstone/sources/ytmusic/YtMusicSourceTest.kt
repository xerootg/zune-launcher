package io.github.xerootg.gemstone.sources.ytmusic

import io.github.xerootg.gemstone.media.LateAddress
import io.github.xerootg.gemstone.media.MediaId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch

class YtMusicSourceTest {
    private val song = MediaId(YtMusicSource.NAME, MediaId.Kind.Track, "v-1")
    private var now = 1_000_000L
    private var asked = 0

    private fun offer(url: String, mime: String = "audio/mp4", bitrate: Int = 128_000, progressive: Boolean = true) = AudioOffer(url, mime, bitrate, progressive)

    private fun source(answer: (String) -> List<AudioOffer>) = YtMusicSource({ asked++; answer(it) }) { now }

    @Test
    fun theStreamIsFoundOnceAndKeptUntilShortlyBeforeItRunsOut() = runBlocking {
        val expires = now / 1000 + 6 * 3600
        val source = source { listOf(offer("https://r1.example/a?expire=$expires&x=1")) }
        assertEquals("https://r1.example/a?expire=$expires&x=1", source.stream(song)?.uri)
        assertEquals("https://r1.example/a?expire=$expires&x=1", source.stream(song)?.uri)
        assertEquals(1, asked)
        // Kept at most five hours, whatever the address says.
        now += 5 * 3600_000L + 1
        source.stream(song)
        assertEquals(2, asked)
    }

    @Test
    fun theHeadersItsHostWantsGoWithTheStream() = runBlocking {
        val source = source { listOf(AudioOffer("https://r1.example/a", "audio/mp4", 128_000, true, mapOf("User-Agent" to "client/1"))) }
        assertEquals(mapOf("User-Agent" to "client/1"), source.stream(song)?.headers)
        assertEquals(mapOf("User-Agent" to "client/1"), source.stream(song)?.headers)
    }

    @Test
    fun anAddressThatRanOutIsForgottenOnceAndAskedAfresh() = runBlocking {
        val source = source { listOf(offer("https://r1.example/a")) }
        source.stream(song)
        assertTrue(source.forgetStream(song))
        assertFalse(source.forgetStream(song))
        source.stream(song)
        assertEquals(2, asked)
    }

    @Test
    fun aSongThatCannotBeResolvedHasNoStreamAndIsPassedOver() = runBlocking {
        assertNull(source { throw IOException("blocked") }.stream(song))
        assertNull(source { throw IllegalStateException("the extractor broke") }.stream(song))
        assertNull(source { listOf(offer("https://r1.example/v", mime = "video/mp4")) }.stream(song))
        assertTrue(source { emptyList() }.passesOver(song))
        assertFalse(source { emptyList() }.passesOver(MediaId("subsonic-1", MediaId.Kind.Track, "1")))
        assertFalse(source { emptyList() }.forgetStream(song))
    }

    @Test
    fun aSongWhoseLookupFailsIsLookedUpOnceAndThenPassedOverAtOnce() = runBlocking {
        val source = source { throw IOException("blocked") }
        // The player asks what kind of stream, then for the stream, then again as it retries.
        repeat(5) { assertNull(source.stream(song)) }
        assertEquals(1, asked)
        // No address was found, so none is let go and the player moves on rather than load it again.
        assertFalse(source.forgetStream(song))
        // A while later the song may play after all.
        now += 61_000
        assertNull(source.stream(song))
        assertEquals(2, asked)
    }

    @Test
    fun asksForASongWhileItIsLookedUpShareTheOneLookup() = runBlocking {
        val gate = CountDownLatch(1)
        val source = source { gate.await(); listOf(offer("https://r1.example/a")) }
        val first = async(Dispatchers.IO) { source.stream(song) }
        val second = async(Dispatchers.IO) { source.stream(song) }
        delay(100)
        gate.countDown()
        assertEquals("https://r1.example/a", first.await()?.uri)
        assertEquals("https://r1.example/a", second.await()?.uri)
        assertEquals(1, asked)
    }

    @Test
    fun anErrorFromTheExtractorIsOnlyASongThatCannotBePlayedNow() = runBlocking {
        // As a library method missing on an older phone, or its script engine running out of stack.
        assertNull(source { throw NoSuchMethodError("java.net.URLDecoder.decode") }.stream(song))
        assertNull(source { throw StackOverflowError() }.stream(song))
    }

    @Test
    fun onlyItsOwnSongsAreResolved() = runBlocking {
        val source = source { listOf(offer("https://r1.example/a")) }
        assertNull(source.stream(MediaId("other", MediaId.Kind.Track, "v-1")))
        assertNull(source.stream(MediaId(YtMusicSource.NAME, MediaId.Kind.Album, "MPREb_a1")))
        assertEquals(0, asked)
    }

    @Test
    fun coversAreAskedAtTheSizeWanted() = runBlocking {
        val source = source { emptyList() }
        val cover = LateAddress.art(YtMusicSource.NAME, "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj")
        assertEquals("https://lh3.googleusercontent.com/abc=w512-h512-l90-rj", source.cover(cover, 512)?.uri)
        // Only ever on the internet, so a load of it is held to the internet.
        assertTrue(source.cover(cover, 512)!!.needsInternet)
        assertEquals("https://yt3.ggpht.com/abc=s512", source.cover(LateAddress.art(YtMusicSource.NAME, "https://yt3.ggpht.com/abc=s576"), 512)?.uri)
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg", source.cover(LateAddress.art(YtMusicSource.NAME, "https://i.ytimg.com/vi/x/hq.jpg"), 512)?.uri)
        assertNull(source.cover(LateAddress.art("other", "https://lh3.googleusercontent.com/abc"), 512))
        assertNull(source.cover(LateAddress.art(YtMusicSource.NAME, "http://plain.example/x"), 512))
    }

    @Test
    fun theStreamChosenIsAPlainAacFileFirstThenOpusAtTheHighestRate() {
        val aacLow = offer("https://r/aac-low", "audio/mp4", 48_000)
        val aacHigh = offer("https://r/aac-high", "audio/mp4", 128_000)
        val opus = offer("https://r/opus", "audio/webm", 160_000)
        val dash = offer("https://r/dash", "audio/mp4", 256_000, progressive = false)
        assertEquals(aacHigh, AudioChoice.best(listOf(opus, aacLow, dash, aacHigh)))
        assertEquals(opus, AudioChoice.best(listOf(opus, dash)))
        assertNull(AudioChoice.best(listOf(dash, offer("http://r/plain", "audio/mp4"), offer("https://r/v", "video/mp4"))))
    }

    @Test
    fun anOfferNeverPrintsItsAddress() {
        assertFalse(offer("https://r/secret").toString().contains("secret"))
    }
}
