package io.github.xerootg.gemstone.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.Socket

/** How far the phone's network reaches right now. */
enum class Reach {
    /** No network at all: nothing is tried, and every screen says so at once. */
    None,

    /**
     * A network with no proven way out to the internet, such as home Wi-Fi whose router has lost
     * its uplink: servers on that network may still answer, so they are still asked.
     */
    Local,

    /** A network that reaches the internet. */
    Internet,
}

/**
 * What the network layer needs to know about the phone's connection: how far it reaches, and,
 * while the phone's default route is not the local network it is on (mobile data carrying the
 * internet because the Wi-Fi has none), the way to reach that local network all the same.
 */
interface NetworkState {
    val reach: StateFlow<Reach>

    /** The local network to reach servers at home through, while it is not the default route; null otherwise. */
    val lan: LanRoute?

    /**
     * Goes up each time the phone joins a network it was not on while its reach stays the same
     * (from mobile data onto home Wi-Fi, say), which may bring servers into reach all the same.
     */
    val joined: StateFlow<Int> get() = neverJoins
}

// For a network state that never says it joined anything; never changed.
private val neverJoins = MutableStateFlow(0)

/** A local network a socket can be bound to, and its own name lookups. */
interface LanRoute {
    /** Sends [socket], not yet connected, through this network. */
    fun bind(socket: Socket)

    /** Looks [host] up with this network's own name servers. */
    fun lookup(host: String): List<InetAddress>
}

/**
 * Runs [action] each time the network reaches further than it did (back from none at all, or the
 * internet coming back to a network that had only reached local servers), and each time the phone
 * joins another network while it has one ([NetworkState.joined]). That is the moment to send what
 * waited and to read what could not be read; a reach that only shrinks says nothing.
 */
fun NetworkState.whenBack(scope: CoroutineScope, action: () -> Unit) {
    scope.launch {
        var before = reach.value
        var joinedBefore = joined.value
        combine(reach, joined, ::Pair).collect { (now, joinedNow) ->
            if (now > before || (joinedNow != joinedBefore && now != Reach.None)) action()
            before = now
            joinedBefore = joinedNow
        }
    }
}

/**
 * Runs [send] now if the phone has a network, each time it reaches further ([whenBack]), and every
 * [everyMs] while it has one. The last is for a server that went down while the phone stayed
 * online: the phone's network says nothing of it coming back, so whatever waited for it is offered
 * again now and then. Each feature sends only what it still holds, and each change once.
 */
fun NetworkState.sendWaitingNowAndThen(scope: CoroutineScope, everyMs: Long, send: () -> Unit) {
    if (reach.value != Reach.None) send()
    whenBack(scope, send)
    scope.launch {
        while (true) {
            delay(everyMs)
            if (reach.value != Reach.None) send()
        }
    }
}
