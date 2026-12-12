package io.github.xerootg.gemstone.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress
import java.net.Socket

/**
 * The phone's network as Android reports it: the default route, and the Wi-Fi or wired network
 * the phone is on, which Android may keep connected without routing through it when it has no
 * way out to the internet. It listens, and asks Android for nothing but, while [holdLocal] says
 * so, to keep a Wi-Fi network up that has no internet. Read at once when made, so the first
 * request after a start already knows where it stands.
 *
 * A network behind a sign-in page (a café's or a hotel's Wi-Fi) is never taken for home: its
 * name servers answer every name with the page's own address, so nothing is sent through it.
 */
class PhoneNetwork(context: Context) : NetworkState {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    // What Android last said, guarded by this object; callbacks come on its own thread.
    private var default: Network? = null
    private var defaultCaps: NetworkCapabilities? = null
    private val locals = LinkedHashMap<Network, NetworkCapabilities>()

    // Without a way to ask, every call is simply tried.
    private val _reach = MutableStateFlow(if (connectivity == null) Reach.Internet else Reach.None)
    override val reach: StateFlow<Reach> = _reach

    private val _joined = MutableStateFlow(0)
    override val joined: StateFlow<Int> = _joined

    @Volatile
    override var lan: LanRoute? = null
        private set

    // The request keeping a Wi-Fi network up, while there is one; guarded by this object.
    private var holding: ConnectivityManager.NetworkCallback? = null

    init {
        connectivity?.let { manager ->
            synchronized(this) {
                default = manager.activeNetwork
                defaultCaps = default?.let(manager::getNetworkCapabilities)
                // The Wi-Fi already carrying everything is no network joined when its first
                // callback comes, so it is known from the start.
                val caps = defaultCaps
                if (caps != null && isLocal(caps)) default?.let { locals[it] = caps }
            }
            settle()
            manager.registerDefaultNetworkCallback(Default())
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            manager.registerNetworkCallback(request, Locals())
        }
    }

    /**
     * Asks Android to keep a Wi-Fi network up even when it has no way out to the internet, while
     * [wanted]: Android may otherwise let it go once mobile data carries the internet and nothing
     * else needs it, and the owner's servers at home would go with it. Asking does not turn Wi-Fi
     * on or change which network carries the rest.
     */
    fun holdLocal(wanted: Boolean) {
        val manager = connectivity ?: return
        synchronized(this) {
            if (wanted == (holding != null)) return
            if (wanted) {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                val callback = object : ConnectivityManager.NetworkCallback() {}
                // Refused (too many requests, say), the listening goes on as before.
                if (runCatching { manager.requestNetwork(request, callback) }.isSuccess) holding = callback
            } else {
                holding?.let { runCatching { manager.unregisterNetworkCallback(it) } }
                holding = null
            }
        }
    }

    // Works out the reach and the local route again from what Android last said; [joinedOne]
    // when that was a network the phone was not on before.
    private fun settle(joinedOne: Boolean = false) = synchronized(this) {
        val all = listOfNotNull(defaultCaps) + locals.values
        val before = _reach.value
        _reach.value = when {
            all.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } -> Reach.Internet
            default != null || locals.isNotEmpty() -> Reach.Local
            else -> Reach.None
        }
        // A reach that changed already says enough; only an unchanged one is told this way.
        if (joinedOne && _reach.value == before && before != Reach.None) _joined.value++
        // A VPN as the default route may carry the home network itself; it is left to do so.
        val vpn = defaultCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val home = locals.keys.firstOrNull { it != default }
        lan = if (home != null && !vpn) Route(home) else null
    }

    // A Wi-Fi or wired network not behind a sign-in page: one the callback for local networks keeps.
    private fun isLocal(caps: NetworkCapabilities) =
        (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)

    // Equal for the same network, so a route worked out again is told apart from a new one.
    private data class Route(private val network: Network) : LanRoute {
        override fun bind(socket: Socket) = network.bindSocket(socket)

        override fun lookup(host: String): List<InetAddress> = network.getAllByName(host).toList()
    }

    private inner class Default : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val joinedOne = synchronized(this@PhoneNetwork) {
                (default != network).also {
                    default = network
                    defaultCaps = caps
                }
            }
            settle(joinedOne)
        }

        override fun onLost(network: Network) {
            synchronized(this@PhoneNetwork) {
                // A new default is told with its own capabilities; only the current one going counts.
                if (default != network) return
                default = null
                defaultCaps = null
            }
            settle()
        }
    }

    private inner class Locals : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val joinedOne = synchronized(this@PhoneNetwork) {
                // Behind a sign-in page it is no home network; it may become one once signed in.
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                    locals.remove(network)
                    false
                } else {
                    (network !in locals).also { locals[network] = caps }
                }
            }
            settle(joinedOne)
        }

        override fun onLost(network: Network) {
            synchronized(this@PhoneNetwork) { locals.remove(network) }
            settle()
        }
    }
}
