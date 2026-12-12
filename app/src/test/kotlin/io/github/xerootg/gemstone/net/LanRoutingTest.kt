package io.github.xerootg.gemstone.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException

class LanRoutingTest {
    private val network = FakeNetwork()
    private val home = InetAddress.getByAddress("nas", byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
    private val public = InetAddress.getByAddress("example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

    // A system resolver that knows only the public name.
    private val system = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = if (hostname == "example.com") listOf(public) else throw UnknownHostException(hostname)
    }

    @Test
    fun aSocketToAHomeAddressGoesThroughTheLocalNetworkWhileTheDefaultIsElsewhere() {
        val lan = FakeLan()
        network.lan = lan
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse())
        // The test server is on this machine; count it as at home, as a private address would be.
        val factory = LanSocketFactory(network, LanNames(network, system = system)) { true }
        factory.createSocket().use { it.connect(InetSocketAddress(server.hostName, server.port), 1000) }
        assertEquals(1, lan.bound.size)
        server.shutdown()
    }

    @Test
    fun withoutALocalRouteOrToAPublicAddressSocketsGoTheDefaultWay() {
        val server = MockWebServer().apply { start() }
        val names = LanNames(network, system = system)
        // No local route: nothing is bound.
        LanSocketFactory(network, names) { true }.createSocket().use { it.connect(InetSocketAddress(server.hostName, server.port), 1000) }
        val lan = FakeLan()
        network.lan = lan
        // A local route, but an address that is not only at home.
        LanSocketFactory(network, names) { false }.createSocket().use { it.connect(InetSocketAddress(server.hostName, server.port), 1000) }
        assertTrue(lan.bound.isEmpty())
        server.shutdown()
    }

    @Test
    fun aNameTheDefaultRouteDoesNotKnowIsAskedOfTheLocalNetworkAndRemembered() {
        val lan = FakeLan(mapOf("nas.example.net" to listOf(home)))
        network.lan = lan
        val names = LanNames(network, system = system)
        assertEquals(listOf(home), names.lookup("nas.example.net"))
        assertTrue(names.fromLan(home))
        // A public name the default route knows never troubles the local network.
        assertEquals(listOf(public), names.lookup("example.com"))
        assertEquals(listOf("nas.example.net"), lan.asked)
        assertFalse(names.fromLan(public))
    }

    @Test
    fun theOwnersServersAndHomeOnlyNamesAreAskedAtHomeFirst() {
        val lan = FakeLan(mapOf("music.example.com" to listOf(home), "nas.local" to listOf(home)))
        network.lan = lan
        val names = LanNames(network, home = { setOf("music.example.com") }, system = system)
        assertEquals(listOf(home), names.lookup("music.example.com"))
        assertEquals(listOf(home), names.lookup("nas.local"))
        assertEquals(listOf("music.example.com", "nas.local"), lan.asked)
    }

    @Test
    fun aLocalNameServerAnsweringTheOwnersNameWithAnAddressNotAtHomeIsPassedOver() {
        // A name server that sends every name to a page of its own, on an address not at home.
        val portal = InetAddress.getByAddress("portal", byteArrayOf(8, 8, 4, 4))
        val lan = FakeLan(mapOf("example.com" to listOf(portal)))
        network.lan = lan
        val names = LanNames(network, home = { setOf("example.com") }, system = system)
        assertEquals(listOf(public), names.lookup("example.com"))
        assertFalse(names.fromLan(portal))
    }

    @Test
    fun anOwnersNameAnsweredWithAnAddressNotAtHomeIsNotTakenWhenTheDefaultWayDoesNotKnowItEither() {
        val portal = InetAddress.getByAddress("portal", byteArrayOf(8, 8, 4, 4))
        val lan = FakeLan(mapOf("music.example.org" to listOf(portal)))
        network.lan = lan
        val names = LanNames(network, home = { setOf("music.example.org") }, system = system)
        try {
            names.lookup("music.example.org")
            fail("an answer passed over was taken")
        } catch (e: UnknownHostException) {
            // Neither way gave an address it may use.
        }
        assertFalse(names.fromLan(portal))
        // Asked again while it is passed over, the fallback alone still refuses it.
        try {
            names.lookup("music.example.org")
            fail("an answer passed over was taken")
        } catch (e: UnknownHostException) {
        }
        assertFalse(names.fromLan(portal))
    }

    @Test
    fun anOwnersNameNeitherWayKnowsIsAskedAtHomeOnceAndNotAgainWhilePassedOver() {
        val lan = FakeLan()
        network.lan = lan
        val names = LanNames(network, home = { setOf("music.example.org") }, system = system)
        repeat(2) {
            try {
                names.lookup("music.example.org")
                fail("it was found")
            } catch (e: UnknownHostException) {
            }
        }
        assertEquals(listOf("music.example.org"), lan.asked)
    }

    @Test
    fun aNameOnlyTheLocalNetworkKnowsIsNotTakenWhenItPointsAwayFromHome() {
        val portal = InetAddress.getByAddress("portal", byteArrayOf(8, 8, 4, 4))
        val lan = FakeLan(mapOf("printer.example.net" to listOf(portal)))
        network.lan = lan
        val names = LanNames(network, system = system)
        try {
            names.lookup("printer.example.net")
            fail("an address not at home was taken from the local network")
        } catch (e: UnknownHostException) {
        }
        assertFalse(names.fromLan(portal))
    }

    @Test
    fun aLocalNameServerThatNeverAnswersCostsTheBoundAndNoMore() {
        val lan = object : LanRoute {
            override fun bind(socket: java.net.Socket) = Unit
            override fun lookup(host: String): List<InetAddress> {
                Thread.sleep(10_000)
                return listOf(home)
            }
        }
        network.lan = lan
        val names = LanNames(network, home = { setOf("example.com") }, system = system, lanLookupMs = 200)
        val started = System.nanoTime()
        assertEquals(listOf(public), names.lookup("example.com"))
        assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(2))
        // A name only it could know fails within the bound too, rather than hanging.
        val again = System.nanoTime()
        try {
            names.lookup("nas.example.net")
            fail("it was found")
        } catch (e: UnknownHostException) {
            assertTrue(System.nanoTime() - again < java.util.concurrent.TimeUnit.SECONDS.toNanos(2))
        }
    }

    @Test
    fun aLocalNetworkThatDidNotAnswerForAnOwnersNameIsNotAskedAgainForAWhile() {
        var asked = 0
        var clock = 0L
        network.lan = object : LanRoute {
            override fun bind(socket: java.net.Socket) = Unit

            override fun lookup(host: String): List<InetAddress> {
                asked++
                Thread.sleep(10_000)
                return listOf(home)
            }
        }
        val names = LanNames(network, home = { setOf("example.com") }, system = system, lanLookupMs = 200, now = { clock })
        assertEquals(listOf(public), names.lookup("example.com"))
        assertEquals(1, asked)
        // The next call to that server goes straight the default way.
        val started = System.nanoTime()
        assertEquals(listOf(public), names.lookup("example.com"))
        assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100))
        assertEquals(1, asked)
        // A minute on, it is given another chance.
        clock += 60_000
        names.lookup("example.com")
        assertEquals(2, asked)
    }

    @Test
    fun addressesFromOneLocalNetworkAreForgottenWhenThePhoneMovesToAnother() {
        network.lan = FakeLan(mapOf("nas.local" to listOf(home)))
        val names = LanNames(network, system = system)
        names.lookup("nas.local")
        assertTrue(names.fromLan(home))
        network.lan = FakeLan()
        assertFalse(names.fromLan(home))
        // And with no local network at all.
        network.lan = FakeLan(mapOf("nas.local" to listOf(home)))
        names.lookup("nas.local")
        network.lan = null
        assertFalse(names.fromLan(home))
    }

    @Test
    fun withoutALocalRouteNamesAreLookedUpAsUsual() {
        val names = LanNames(network, home = { setOf("example.com") }, system = system)
        assertEquals(listOf(public), names.lookup("example.com"))
    }

    @Test
    fun onlyPrivateLinkLocalAndUniqueLocalAddressesCountAsHome() {
        assertTrue(onlyLocal(home))
        assertTrue(onlyLocal(InetAddress.getByName("10.0.0.5")))
        assertTrue(onlyLocal(InetAddress.getByName("169.254.10.1")))
        assertTrue(onlyLocal(InetAddress.getByName("fd12:3456::1")))
        assertFalse(onlyLocal(public))
        assertFalse(onlyLocal(InetAddress.getByName("127.0.0.1")))
        assertFalse(onlyLocal(InetAddress.getByName("100.64.0.1")))
    }

    @Test
    fun backOnANetworkOrReachingFurtherRunsTheActionButShrinkingDoesNot() = runTest(UnconfinedTestDispatcher()) {
        val reach = MutableStateFlow(Reach.Internet)
        val state = object : NetworkState {
            override val reach = reach
            override val lan: LanRoute? = null
        }
        var ran = 0
        val watching = CoroutineScope(coroutineContext + Job())
        state.whenBack(watching) { ran++ }
        reach.value = Reach.None
        assertEquals(0, ran)
        reach.value = Reach.Local
        assertEquals(1, ran)
        reach.value = Reach.Internet
        assertEquals(2, ran)
        reach.value = Reach.Local
        assertEquals(2, ran)
        watching.coroutineContext[Job]!!.cancel()
    }

    @Test
    fun joiningAnotherNetworkWithTheSameReachRunsTheActionButNotWithNoNetwork() = runTest(UnconfinedTestDispatcher()) {
        val network = FakeNetwork(Reach.Internet)
        var ran = 0
        val watching = CoroutineScope(coroutineContext + Job())
        network.whenBack(watching) { ran++ }
        // From mobile data onto home Wi-Fi: still the internet, but home servers may answer now.
        network.joined.value++
        assertEquals(1, ran)
        network.reach.value = Reach.None
        network.joined.value++
        assertEquals(1, ran)
        watching.coroutineContext[Job]!!.cancel()
    }
}
