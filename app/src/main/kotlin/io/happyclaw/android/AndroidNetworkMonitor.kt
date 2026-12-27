package io.happyclaw.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.receiveAsFlow

class AndroidNetworkMonitor(context: Context) : NetworkMonitor {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val networkChanges = Channel<Unit>(Channel.CONFLATED)
    override val changes: Flow<Unit> = networkChanges.receiveAsFlow()

    override val available = callbackFlow {
        fun online() = runCatching {
            manager?.getNetworkCapabilities(manager.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(false)
        val tracker = DefaultNetworkTracker<RouteInfo>(
            availability = { trySend(it) },
            change = { networkChanges.trySend(Unit) },
        )
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = tracker.onAvailable(network.networkHandle)

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                tracker.onValidation(network.networkHandle,
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                tracker.onLink(network.networkHandle, LinkSnapshot(
                    addresses = linkProperties.linkAddresses.mapTo(mutableSetOf()) { it.address to it.prefixLength },
                    dnsServers = linkProperties.dnsServers.toList(),
                    routes = linkProperties.routes.toSet(),
                ))
            }

            override fun onLost(network: Network) = tracker.onLost(network.networkHandle, online())
        }
        val registered = runCatching { manager?.registerDefaultNetworkCallback(callback); true }.getOrDefault(false)
        trySend(online())
        awaitClose { if (registered) runCatching { manager?.unregisterNetworkCallback(callback) } }
    }
}

// DNS priority matters, but reordering the same addresses or routes does not change the path.
internal data class LinkSnapshot<R>(
    val addresses: Set<Pair<InetAddress, Int>>,
    val dnsServers: List<InetAddress>,
    val routes: Set<R>,
)

/** Owned by one registration and called serially on ConnectivityManager's callback thread. */
internal class DefaultNetworkTracker<R>(
    private val availability: (Boolean) -> Unit,
    private val change: () -> Unit,
) {
    private var activeHandle: Long? = null
    private var pendingHandoff = false
    private var validated = false
    private var link: LinkSnapshot<R>? = null

    fun onAvailable(handle: Long) {
        if (handle == activeHandle) return
        val handoff = activeHandle != null || pendingHandoff
        activeHandle = handle
        pendingHandoff = false
        validated = false
        link = null
        if (handoff) change()
        availability(true)
    }

    fun onLost(handle: Long, stillOnline: Boolean) {
        if (handle != activeHandle) return
        activeHandle = null
        // A replacement can already be online before its onAvailable arrives.
        pendingHandoff = stillOnline
        availability(stillOnline)
    }

    fun onValidation(handle: Long, isValidated: Boolean) {
        if (handle != activeHandle || validated == isValidated) return
        validated = isValidated
        // AppStore deduplicates availability. Wake it even if onAvailable already sent true.
        if (validated) change()
    }

    fun onLink(handle: Long, snapshot: LinkSnapshot<R>) {
        if (handle != activeHandle) return
        val previous = link
        link = snapshot
        if (previous != null && previous != snapshot) change()
    }
}
