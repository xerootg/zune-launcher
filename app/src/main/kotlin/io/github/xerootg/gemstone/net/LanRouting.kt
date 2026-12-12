package io.github.xerootg.gemstone.net

import okhttp3.Dns
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.SocketFactory

/**
 * Keeps servers at home reachable while the phone's default route is not the home network: with
 * the router's uplink down, Android carries the internet over mobile data, and a server at a
 * private address would then be tried over mobile data, where it can never answer. Every socket
 * this makes is sent through the local network instead when it connects to an address that can
 * only be there: a private, link-local or unique-local address, or one that only the local
 * network's own name servers knew. Everything else goes the default way.
 */
class LanSocketFactory(
    private val network: NetworkState,
    private val names: LanNames,
    private val local: (InetAddress) -> Boolean = ::onlyLocal,
) : SocketFactory() {
    override fun createSocket(): Socket = Routed()

    override fun createSocket(host: String, port: Int): Socket = Routed().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        Routed().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket = Routed().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        Routed().apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }

    // Bound to its network only now, when the address it goes to is known; a socket can only be
    // bound before it connects.
    private inner class Routed : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val address = (endpoint as? InetSocketAddress)?.address
            val route = network.lan
            if (route != null && address != null && (local(address) || names.fromLan(address))) route.bind(this)
            super.connect(endpoint, timeout)
        }
    }
}

/**
 * Name lookups that still find servers at home while the default route is elsewhere: a name the
 * default route's name servers do not know is asked of the local network's, and so is first any
 * name the owner's own servers use ([home]), since a home name server may answer for it with the
 * address inside the home. The addresses found that way are remembered, so the sockets to them
 * go through the local network too, until the local network changes.
 *
 * The local network is trusted only so far. Its answer for one of the owner's names stands only
 * when every address in it can only be at home; any other answer (a name server sending every
 * name somewhere of its own choosing) is passed over for the default way's. And each question to
 * it is given [lanLookupMs] at most, so a local network whose name servers never answer (a
 * camera's own Wi-Fi, say) costs a call that long and no more before the default way is asked;
 * an owner's name the local network did not answer well for is not asked of it again for
 * [passMs], so later calls to that server do not each pay it.
 */
class LanNames(
    private val network: NetworkState,
    private val home: () -> Set<String> = { emptySet() },
    private val system: Dns = Dns.SYSTEM,
    private val lanLookupMs: Long = LAN_LOOKUP_MS,
    private val passMs: Long = PASS_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : Dns {
    // Addresses only the local network gave, for the network they came from; a few dozen at most.
    // Both guarded by [lanAddresses].
    private val lanAddresses = HashSet<InetAddress>()
    private var cameFrom: LanRoute? = null

    // The owner's names the local network did not answer well for, and when; guarded by [lanAddresses].
    private val passedOver = HashMap<String, Long>()

    /** Whether [address] came from the local network's own name servers, the one the phone is on now. */
    fun fromLan(address: InetAddress): Boolean = synchronized(lanAddresses) {
        current()
        address in lanAddresses
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val route = synchronized(lanAddresses) { current() } ?: return system.lookup(hostname)
        val name = hostname.lowercase().trimEnd('.')
        val owners = homeName(name)
        if (owners && !passedLately(route, name)) {
            val found = ask(route, hostname)
            if (found != null && found.all(::onlyLocal)) return remembered(route, found)
            // Not known at home, or not with an address at home: the default way may know it.
            synchronized(lanAddresses) { if (current() == route) passedOver[name] = now() }
        }
        return try {
            system.lookup(hostname)
        } catch (e: UnknownHostException) {
            // One of the owner's names was asked of the local network above, or was passed over
            // moments ago: it is not asked again here, so neither the trust rule nor the wait
            // after a local network that did not answer is ever got round this way.
            if (owners) throw e
            // Only an answer wholly at home is taken from the local network, for any name: one
            // that points elsewhere would bind a connection to the Wi-Fi it does not belong on.
            ask(route, hostname)?.takeIf { it.all(::onlyLocal) }?.let { remembered(route, it) } ?: throw e
        }
    }

    // Under [lanAddresses]. The local network now; what another one gave is forgotten.
    private fun current(): LanRoute? {
        val now = network.lan
        if (now != cameFrom) {
            lanAddresses.clear()
            passedOver.clear()
            cameFrom = now
        }
        return now
    }

    // Whether the local network [route] was asked for [name] moments ago without a good answer.
    private fun passedLately(route: LanRoute, name: String): Boolean = synchronized(lanAddresses) {
        current() == route && passedOver[name]?.let { now() - it < passMs } == true
    }

    // What [route]'s name servers say for [host] within [lanLookupMs]; null when they do not know
    // it, or do not answer in time.
    private fun ask(route: LanRoute, host: String): List<InetAddress>? {
        val asked = lookups.submit<List<InetAddress>> { route.lookup(host) }
        return try {
            asked.get(lanLookupMs, TimeUnit.MILLISECONDS).takeIf { it.isNotEmpty() }
        } catch (e: TimeoutException) {
            asked.cancel(true)
            null
        } catch (e: ExecutionException) {
            null
        } catch (e: InterruptedException) {
            asked.cancel(true)
            Thread.currentThread().interrupt()
            null
        }
    }

    // [name] already lowercased, without a final dot.
    private fun homeName(name: String): Boolean {
        return name in home() || '.' !in name || LOCAL_SUFFIXES.any { name.endsWith(it) }
    }

    // Kept only while [route] is still the local network, so an answer that arrives after a
    // change does not join the next network's.
    private fun remembered(route: LanRoute, found: List<InetAddress>): List<InetAddress> {
        synchronized(lanAddresses) { if (current() == route) lanAddresses += found }
        return found
    }

    private companion object {
        // Names that only ever mean something inside a home network.
        val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain")

        const val LAN_LOOKUP_MS = 2_000L
        const val PASS_MS = 60_000L

        // Lookups on the local network run here, so one that hangs can be given up on; the
        // threads end once idle, and never hold the app open.
        val lookups: ExecutorService = Executors.newCachedThreadPool { work -> Thread(work, "lan-names").apply { isDaemon = true } }
    }
}

/** Whether [address] can only be on a local network: private, link-local, or a unique-local IPv6 address. */
fun onlyLocal(address: InetAddress): Boolean = when {
    address.isLoopbackAddress -> false
    address.isSiteLocalAddress || address.isLinkLocalAddress -> true
    // fc00::/7, which Java does not count as site-local.
    address is Inet6Address -> (address.address[0].toInt() and 0xfe) == 0xfc
    else -> false
}
