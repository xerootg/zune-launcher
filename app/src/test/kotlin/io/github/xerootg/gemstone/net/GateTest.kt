package io.github.xerootg.gemstone.net

import io.github.xerootg.gemstone.media.SourceTrouble
import io.github.xerootg.gemstone.sources.CALL_SECONDS
import io.github.xerootg.gemstone.sources.CONNECT_SECONDS
import io.github.xerootg.gemstone.sources.READ_SECONDS
import io.github.xerootg.gemstone.sources.ServerException
import io.github.xerootg.gemstone.sources.fetch
import io.github.xerootg.gemstone.sources.signInStaysHome
import io.github.xerootg.gemstone.sources.sourceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLPeerUnverifiedException

class GateTest {
    private lateinit var server: MockWebServer
    private val network = FakeNetwork()
    private var now = 0L
    private val gate = Gate(network, limit = 2, restMs = 1_000) { now }

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() = server.shutdown()

    private fun get(client: OkHttpClient, url: String = server.url("/").toString()): String = runBlocking {
        client.fetch(Request.Builder().url(url).build()) { it.body!!.string() }
    }

    private fun failure(block: () -> Unit): IOException? = try {
        block()
        null
    } catch (e: IOException) {
        e
    }

    @Test
    fun withNoNetworkNothingIsTriedAndTheFailureSaysOffline() {
        network.reach.value = Reach.None
        val started = System.nanoTime()
        val error = failure { get(gatedClient(network, gate)) }
        assertTrue(error is NoNetwork)
        assertEquals(0, server.requestCount)
        // At once, not after a timeout.
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1))
        assertEquals(SourceTrouble.Offline, classify(error!!))
        assertTrue(neverLeft(error))
    }

    @Test
    fun aLocalNetworkStillReachesAServerAtHome() {
        network.reach.value = Reach.Local
        server.enqueue(MockResponse().setBody("hello"))
        assertEquals("hello", get(gatedClient(network, gate)))
    }

    @Test
    fun aServiceOnTheInternetIsNotTriedOverALocalNetworkOnly() {
        network.reach.value = Reach.Local
        val error = failure { get(gatedClient(network, gate).internetOnly(gate)) }
        assertTrue(error is NoInternet)
        assertEquals(SourceTrouble.Offline, classify(error!!))
        assertEquals(0, server.requestCount)
        network.reach.value = Reach.Internet
        server.enqueue(MockResponse().setBody("hello"))
        assertEquals("hello", get(gatedClient(network, gate).internetOnly(gate)))
    }

    @Test
    fun aServiceOnTheInternetFailsAtOnceOverALocalNetworkOnlyEvenWhileEveryTurnIsTaken() = runBlocking {
        network.reach.value = Reach.Local
        // Both turns are held by calls to a server at home that do not end.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val busy = List(2) { async(Dispatchers.IO) { gate.around("home.example", needsInternet = false) { held.await() } } }
        while (gate.turnsTaken() < 2) kotlinx.coroutines.delay(10)
        val began = System.nanoTime()
        val error = failure { get(gatedClient(network, gate).internetOnly(gate)) }
        assertTrue("$error", error is NoInternet)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        assertEquals(0, server.requestCount)
        held.complete(Unit)
        busy.awaitAll()
        Unit
    }

    @Test
    fun aRequestTaggedForTheInternetIsNotTriedOverALocalNetworkOnlyThroughTheSharedClient() {
        network.reach.value = Reach.Local
        val tagged = Request.Builder().url(server.url("/")).needsInternet().build()
        val error = failure { runBlocking { gatedClient(network, gate).fetch(tagged) { it.body!!.string() } } }
        assertTrue(error is NoInternet)
        assertEquals(0, server.requestCount)
        // The same client still reaches a server at home with a request not tagged.
        server.enqueue(MockResponse().setBody("hello"))
        assertEquals("hello", get(gatedClient(network, gate)))
    }

    @Test
    fun aCallMadeAroundTheGateIsHeldToItsLimitWhileWaitingForATurnTooAndItsServerDoesNotRest() = runBlocking {
        // Both turns are taken by calls that do not end.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val busy = List(2) { async(Dispatchers.IO) { gate.around("busy.example", needsInternet = false) { held.await() } } }
        while (gate.turnsTaken() < 2) kotlinx.coroutines.delay(10)
        val began = System.nanoTime()
        val error = try {
            gate.around("signin.example", needsInternet = true, withinMs = 300) { "never" }
            null
        } catch (e: IOException) {
            e
        }
        assertTrue(error is SocketTimeoutException)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 2_000)
        // Waiting for a turn says nothing of the server: it is asked at once next time.
        assertFalse(gate.resting("signin.example"))
        held.complete(Unit)
        busy.awaitAll()
        assertEquals("asked", gate.around("signin.example", needsInternet = true, withinMs = 300) { "asked" })
    }

    @Test
    fun aCallMadeAroundTheGateThatRunsPastItsLimitFailsAsATimeout() = runBlocking {
        val error = try {
            gate.around("slow.example", needsInternet = false, withinMs = 100) { kotlinx.coroutines.awaitCancellation() }
        } catch (e: IOException) {
            e
        }
        assertTrue(error is SocketTimeoutException)
        assertTrue(gate.resting("slow.example"))
    }

    @Test
    fun everyCallIsHeldToBoundedTimes() {
        val client = sourceHttpClient(gate)
        assertEquals(TimeUnit.SECONDS.toMillis(CONNECT_SECONDS).toInt(), client.connectTimeoutMillis)
        assertEquals(TimeUnit.SECONDS.toMillis(READ_SECONDS).toInt(), client.readTimeoutMillis)
        assertEquals(TimeUnit.SECONDS.toMillis(CALL_SECONDS).toInt(), client.callTimeoutMillis)
        // The internet-only one keeps them, and the same gate.
        assertEquals(client.callTimeoutMillis, client.internetOnly(gate).callTimeoutMillis)
        assertTrue(gate.interceptor in client.interceptors)
    }

    @Test
    fun aServerThatNeverAnswersEndsTheCallWithinItsTime() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = sourceHttpClient(gate).newBuilder().callTimeout(1, TimeUnit.SECONDS).build()
        val started = System.nanoTime()
        val error = failure { get(client) }!!
        assertEquals(SourceTrouble.Unreachable, classify(error))
        // A timeout may come after the request left, so it is never counted as never sent.
        assertFalse(neverLeft(error))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
    }

    @Test
    fun aServerThatDidNotAnswerRestsSoTheNextCallsFailAtOnceUntilItIsForgiven() {
        // A port nothing listens on: the connection is refused.
        val closed = ServerSocket(0).use { it.localPort }
        val dead = "http://127.0.0.1:$closed/"
        val client = gatedClient(network, gate)
        assertTrue(failure { get(client, dead) } is ConnectException)
        // Resting: refused before it goes, and certainly never sent.
        val resting = failure { get(client, dead) }!!
        assertTrue(resting is Resting)
        assertTrue(neverLeft(resting))
        assertEquals(SourceTrouble.Unreachable, classify(resting))
        assertTrue(gate.resting("127.0.0.1"))
        // Another server is not held up by it.
        server.enqueue(MockResponse().setBody("hello"))
        assertEquals("hello", get(client, server.url("/").toString().replace("127.0.0.1", "localhost")))
        // After its rest, or once forgiven, it is asked again.
        now += 1_000
        assertTrue(failure { get(client, dead) } is ConnectException)
        gate.forgive()
        assertFalse(gate.resting("127.0.0.1"))
    }

    @Test
    fun aServerThatAnswersBadlyDoesNotRest() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody("hello"))
        val client = gatedClient(network, gate)
        get(client)
        assertEquals("hello", get(client))
        assertFalse(gate.resting(server.hostName))
    }

    @Test
    fun onlySoManyRequestsAreOnTheirWayAtOnce() {
        val inside = AtomicInteger()
        val most = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val now = inside.incrementAndGet()
                most.accumulateAndGet(now, ::maxOf)
                Thread.sleep(100)
                inside.decrementAndGet()
                return MockResponse().setBody("ok")
            }
        }
        val client = gatedClient(network, gate)
        runBlocking(Dispatchers.IO) { (1..6).map { async { get(client) } }.awaitAll() }
        assertEquals(6, server.requestCount)
        assertTrue("at most two at once, saw ${most.get()}", most.get() <= 2)
    }

    @Test
    fun aRequestMadeWithoutOkHttpPassesTheSameGate() = runBlocking {
        network.reach.value = Reach.Local
        var ran = false
        try {
            gate.around("auth.example", needsInternet = true) { ran = true }
            fail("it went out")
        } catch (e: NoInternet) {
            assertFalse(ran)
        }
        network.reach.value = Reach.Internet
        try {
            gate.around("auth.example", needsInternet = true) { throw SocketTimeoutException("timed out") }
        } catch (e: SocketTimeoutException) {
            // Its server did not answer: it rests like any other.
        }
        assertTrue(gate.resting("auth.example"))
        assertTrue(failure { runBlocking { gate.around("auth.example", needsInternet = true) { } } } is Resting)
    }

    @Test
    fun onlyFailuresBeforeAnythingLeftCountAsNeverSent() {
        assertTrue(neverLeft(ConnectException("refused")))
        assertTrue(neverLeft(IOException("wrapped", NoNetwork())))
        assertTrue(neverLeft(Resting()))
        assertFalse(neverLeft(SocketTimeoutException("timeout")))
        assertFalse(neverLeft(IOException("connection reset")))
    }

    @Test
    fun everyKindOfFailureIsNamedOnce() {
        assertEquals(SourceTrouble.Offline, classify(NoNetwork()))
        assertEquals(SourceTrouble.Offline, classify(NoInternet()))
        assertEquals(SourceTrouble.Unreachable, classify(SocketTimeoutException()))
        assertEquals(SourceTrouble.Untrusted, classify(SSLPeerUnverifiedException("name")))
        assertEquals(SourceTrouble.Failed, classify(SerializationException("bad")))
        assertEquals(SourceTrouble.WrongSignIn, classify(ServerException(SourceTrouble.WrongSignIn, aboutServer = true, "401")))
        assertEquals(SourceTrouble.WrongSignIn, statusTrouble(401))
        assertEquals(SourceTrouble.Failed, statusTrouble(500))
        // Only the network's failures let a saved answer stand in.
        assertTrue(outOfReach(SourceTrouble.Offline) && outOfReach(SourceTrouble.Unreachable))
        assertFalse(outOfReach(SourceTrouble.WrongSignIn) || outOfReach(SourceTrouble.Untrusted) || outOfReach(SourceTrouble.Failed))
    }

    @Test
    fun everyScreenNamesATroubleTheSameWay() {
        assertEquals("offline", troubleWords(SourceTrouble.Offline, "google keep"))
        assertEquals("google keep unreachable", troubleWords(SourceTrouble.Unreachable, "google keep"))
        assertEquals("vikunja unreachable", troubleWords(SourceTrouble.Unreachable, "vikunja"))
        assertEquals("offline · showing what was saved moments ago", savedWords(SourceTrouble.Offline, "vikunja", 0, 0))
        assertEquals("vikunja unreachable · showing what was saved 2 h ago", savedWords(SourceTrouble.Unreachable, "vikunja", 0, 2 * 60 * 60_000))
    }

    @Test
    fun everyRedirectHopPassesTheGate() {
        val elsewhere = server.url("/there").newBuilder().host("127.0.0.1").build()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.toString()))
        server.enqueue(MockResponse().setBody("there"))
        val client = sourceHttpClient(gate).signInStaysHome()
        // The host it is sent on to has just failed: that hop is refused before it goes.
        gate.failed("127.0.0.1", ConnectException("refused"))
        val refused = failure { get(client, server.url("/").newBuilder().host("localhost").build().toString()) }
        assertTrue(refused is Resting)
        assertEquals(1, server.requestCount)
    }

}
