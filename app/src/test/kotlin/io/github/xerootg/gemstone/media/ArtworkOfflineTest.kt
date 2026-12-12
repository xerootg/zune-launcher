package io.github.xerootg.gemstone.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import io.github.xerootg.gemstone.data.HashedFiles
import io.github.xerootg.gemstone.net.FakeNetwork
import io.github.xerootg.gemstone.net.Gate
import io.github.xerootg.gemstone.net.Reach
import io.github.xerootg.gemstone.net.gatedClient
import io.github.xerootg.gemstone.net.SavedAnswers
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Server covers shown from the copies kept on the phone while their server cannot be reached. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtworkOfflineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var files: SavedAnswers
    private val cover = LateAddress.art("subsonic-1", "al-1")
    private val step = Artwork.step(64)

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        files = SavedAnswers(HashedFiles(folder.newFolder("covers"), 64L shl 20))
    }

    @After
    fun stop() = server.shutdown()

    // Covers as a source hands them out: an address made on the phone, with no call to make it.
    private fun artwork(http: OkHttpClient = OkHttpClient(), owner: String? = "") = Artwork(
        RuntimeEnvironment.getApplication(),
        emptyFlow(),
        emptyFlow(),
        { artwork, _ -> Stream(server.url("/cover/" + LateAddress.artKeyOf(artwork)).toString()) },
        http,
        files,
        { owner },
    )

    private fun SavedAnswers.write(artwork: String, step: Int, bytes: ByteArray) = write("$step|$artwork", bytes)

    private fun SavedAnswers.read(artwork: String, step: Int): ByteArray? = read("$step|$artwork")?.bytes

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun picture(bytes: ByteArray) = MockResponse().setBody(Buffer().write(bytes)).setHeader("Content-Type", "image/png")

    @Test
    fun aCoverOnlyOnTheInternetIsNotAskedForOverALocalNetworkOnly() = runBlocking {
        val network = FakeNetwork(Reach.Local)
        val art = Artwork(
            RuntimeEnvironment.getApplication(),
            emptyFlow(),
            emptyFlow(),
            { artwork, _ -> Stream(server.url("/cover/" + LateAddress.artKeyOf(artwork)).toString(), needsInternet = true) },
            gatedClient(network, Gate(network)),
            files,
        )
        assertNull(art.load(cover, 64))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aKeptCoverShowsAtOnceWhileItsServerDoesNotAnswer() = runBlocking {
        files.write(cover, step, png(Color.RED))
        // The server takes the connection and never answers.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val art = artwork(OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build())
        val began = System.nanoTime()
        val shown = art.load(cover, 64)!!
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        assertEquals(Color.RED, shown.asAndroidBitmap().getPixel(10, 10))

        // The server is asked afterwards; its silence has the cover asked again once the network is back.
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        withTimeout(5_000) {
            while (art.versions.value[cover] != 1) {
                art.reconnected()
                delay(50)
            }
        }

        // Back, the server gives a new cover: it is kept and replaces the one shown.
        server.enqueue(picture(png(Color.BLUE)))
        assertEquals(Color.RED, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        withTimeout(5_000) { art.versions.first { (it[cover] ?: 0) >= 2 } }
        assertEquals(Color.BLUE, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        assertArrayEquals(png(Color.BLUE), files.read(cover, step))
        // Asked once since everything was last dropped: showing it again asks nothing more.
        delay(300)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aKeptCoverDoesNotStandInForARefusedSignIn() = runBlocking {
        files.write(cover, step, png(Color.RED))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val art = artwork()
        // Shown at once from what was kept, before the server is asked.
        assertEquals(Color.RED, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        // The server turns the sign-in down: the kept copy goes, and the cover is asked again.
        withTimeout(5_000) { art.versions.first { (it[cover] ?: 0) >= 1 } }
        assertNull(art.load(cover, 64))
        assertEquals(2, server.requestCount)
        // Once the server gives a cover again, it shows, and is kept.
        server.enqueue(picture(png(Color.BLUE)))
        art.reconnected()
        assertEquals(Color.BLUE, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        assertArrayEquals(png(Color.BLUE), files.read(cover, step))
    }

    @Test
    fun aCoverTurnedDownIsNotShownFromWhatWasKeptOnceTheServerIsOutOfReachEither() = runBlocking {
        files.write(cover, step, png(Color.RED))
        server.enqueue(MockResponse().setResponseCode(401))
        val art = artwork()
        assertEquals(Color.RED, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        withTimeout(5_000) { art.versions.first { (it[cover] ?: 0) >= 1 } }
        // Then the server goes out of reach: the copy kept from before the refusal still does not stand in.
        server.shutdown()
        assertNull(art.load(cover, 64))
        art.reconnected()
        assertNull(art.load(cover, 64))
    }

    @Test
    fun aCoverTurnedDownStaysGoneFromWhatWasKeptAfterARestartOffline() = runBlocking {
        files.write(cover, step, png(Color.RED))
        server.enqueue(MockResponse().setResponseCode(401))
        val art = artwork()
        assertEquals(Color.RED, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        withTimeout(5_000) { art.versions.first { (it[cover] ?: 0) >= 1 } }
        // The app starts again with the server out of reach: nothing of the refused cover shows.
        server.shutdown()
        assertNull(artwork().load(cover, 64))
        assertNull(files.read(cover, step))
    }

    @Test
    fun aCoverKeptForOneAccountIsNeverShownForWhoeverItIsSignedInAsNext() = runBlocking {
        server.enqueue(picture(png(Color.BLUE)))
        assertEquals(Color.BLUE, artwork(owner = "owner-key").load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        server.shutdown()
        // Offline, the same source signed in as someone else shows nothing kept for the first.
        assertNull(artwork(owner = "someone-key").load(cover, 64))
        // Nor is anything kept read while who it belongs to is not known yet.
        assertNull(artwork(owner = null).load(cover, 64))
        // The first account still has its own.
        assertEquals(Color.BLUE, artwork(owner = "owner-key").load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
    }

    @Test
    fun aCoverTurnedDownWhenAskedAtAnotherSizeLetsEverySavedCopyGo() = runBlocking {
        files.write(cover, step, png(Color.RED))
        server.enqueue(MockResponse().setResponseCode(401))
        val art = artwork()
        // A size never saved goes to the server at once, which turns it down.
        assertNull(art.load(cover, 512))
        assertNull(files.read(cover, step))
        server.shutdown()
        assertNull(art.load(cover, 64))
    }

    @Test
    fun aRefreshStillOnItsWayWhenTheCoverIsTurnedDownSavesNothing() = runBlocking {
        files.write(cover, step, png(Color.RED))
        val release = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (asked.incrementAndGet() == 1) {
                    // The refresh of the saved copy, held until the cover has been turned down.
                    release.await(5, TimeUnit.SECONDS)
                    picture(png(Color.BLUE))
                } else {
                    MockResponse().setResponseCode(401)
                }
        }
        val art = artwork()
        assertEquals(Color.RED, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        withTimeout(5_000) { while (asked.get() < 1) delay(10) }
        // Asked at another size meanwhile, the server turns it down: every saved copy goes.
        assertNull(art.load(cover, 512))
        release.countDown()
        delay(500)
        // The refresh that was on its way does not bring a copy back.
        assertNull(files.read(cover, step))
    }

    @Test
    fun aPictureOnTheInternetIsNotAskedForOverALocalNetworkOnlyButOneAtHomeIs() = runBlocking {
        val network = FakeNetwork(Reach.Local)
        val passed = java.util.concurrent.atomic.AtomicInteger()
        val http = gatedClient(network, Gate(network)).newBuilder().addInterceptor { chain -> passed.incrementAndGet(); chain.proceed(chain.request()) }.build()
        fun art(onInternet: Boolean) = Artwork(RuntimeEnvironment.getApplication(), emptyFlow(), emptyFlow(), { _, _ -> null }, http, files, { "" }, { onInternet })
        assertNull(art(onInternet = true).load("https://icons.example.org/app.png", 64))
        assertEquals(0, passed.get())
        // On the owner's own server, it goes over the local network.
        art(onInternet = false).load("https://nas.example.org/app.png", 64)
        assertEquals(1, passed.get())
    }

    @Test
    fun aCoverNeverKeptThatCannotBeFetchedIsFetchedAgainOnceTheNetworkIsBack() = runBlocking {
        val port = server.port
        server.shutdown()
        val art = artwork()
        assertNull(art.load(cover, 64))
        assertNull(files.read(cover, step))
        art.reconnected()
        assertEquals(1, art.versions.value[cover])

        server = MockWebServer().apply { start(port) }
        server.enqueue(picture(png(Color.GREEN)))
        assertEquals(Color.GREEN, art.load(cover, 64)!!.asAndroidBitmap().getPixel(10, 10))
        assertArrayEquals(png(Color.GREEN), files.read(cover, step))
    }

    @Test
    fun aServerThatDoesNotAnswerIsNotSentARequestForEveryCoverInView() = runBlocking {
        // Nothing saved: every cover in view would go to the server, which takes the connection and never answers.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val gate = Gate(FakeNetwork())
        val http = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).addInterceptor(gate.interceptor).build()
        val art = artwork(http)
        assertNull(art.load(LateAddress.art("subsonic-1", "al-1"), 64))
        // Once it has failed, the rest of the grid fails at once through the one gate, asking it nothing.
        val began = System.nanoTime()
        for (n in 2..6) assertNull(art.load(LateAddress.art("subsonic-1", "al-$n"), 64))
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        assertEquals(1, server.requestCount)
        // Back, they are asked again.
        gate.forgive()
        server.enqueue(picture(png(Color.GREEN)))
        art.reconnected()
        assertEquals(Color.GREEN, art.load(LateAddress.art("subsonic-1", "al-2"), 64)!!.asAndroidBitmap().getPixel(10, 10))
    }
}
