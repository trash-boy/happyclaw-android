package io.happyclaw.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
        var activeHandle: Long? = null
        fun online() = runCatching {
            manager?.getNetworkCapabilities(manager.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val handle = network.networkHandle
                if (activeHandle != null && activeHandle != handle) networkChanges.trySend(Unit)
                activeHandle = handle
                trySend(true)
            }
            override fun onLost(network: Network) {
                val stillOnline = online()
                // Keep the previous handle while another network is already active so the
                // subsequent onAvailable(replacement) still detects a network handoff.
                if (!stillOnline && activeHandle == network.networkHandle) activeHandle = null
                trySend(stillOnline)
            }
        }
        val registered = runCatching { manager?.registerDefaultNetworkCallback(callback); true }.getOrDefault(false)
        trySend(online())
        awaitClose { if (registered) runCatching { manager?.unregisterNetworkCallback(callback) } }
    }
}
