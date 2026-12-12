package io.github.xerootg.gemstone.net

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** A phone network the test sets by hand: how far it reaches, and a local network to route through. */
class FakeNetwork(reach: Reach = Reach.Internet) : NetworkState {
    override val reach = MutableStateFlow(reach)
    override var lan: LanRoute? = null
    override val joined = MutableStateFlow(0)
}

/** A local network that only notes what was sent through it, and knows the names it is given. */
class FakeLan(private val names: Map<String, List<InetAddress>> = emptyMap()) : LanRoute {
    val bound = ArrayList<Socket>()
    val asked = ArrayList<String>()

    override fun bind(socket: Socket) {
        bound += socket
    }

    override fun lookup(host: String): List<InetAddress> {
        asked += host
        return names[host] ?: throw java.net.UnknownHostException(host)
    }
}

/** A client held to the phone's [network] through a gate of its own, as the app's own is, with short timeouts for tests. */
fun gatedClient(network: NetworkState, gate: Gate = Gate(network)): OkHttpClient = OkHttpClient.Builder()
    .callTimeout(5, TimeUnit.SECONDS)
    .addInterceptor(gate.interceptor)
    .build()
