package com.example.vpnygg.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Watches the underlying (non-VPN) network and tells the runtime to recover
 * after a Wi-Fi/cellular handover.
 *
 * Only onAvailable/onLost is not enough: during a tower switch the default
 * network can be "available" long before it can actually route traffic, and
 * restarting Yggstack at that moment leaves the overlay dead until its native
 * peer backoff expires (minutes). We therefore wait for a validated, non-VPN
 * network and also listen to capability/link changes.
 */
class ConnectivityWatcher(
    context: Context,
    private val orchestrator: RuntimeOrchestrator,
    private val scope: CoroutineScope,
) {
    private var pending: Job? = null
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    // ConnectivityManager.allNetworks is deprecated. Track the networks from
    // callbacks instead; this also gives us their latest capabilities.
    private val trackedNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()

    init {
        runCatching {
            // Watch every underlying network, not just the default one: while
            // the VPN is active the default network is our own TUN, so a WiFi
            // or cellular handover would otherwise be invisible here.
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            manager?.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val capabilities = manager?.getNetworkCapabilities(network)
                    if (capabilities == null) {
                        schedule()
                        return
                    }
                    updateTracked(network, capabilities)
                    if (!isVpn(capabilities)) schedule()
                }

                override fun onLost(network: Network) {
                    trackedNetworks.remove(network)
                    schedule()
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    updateTracked(network, capabilities)
                    if (!isVpn(capabilities)) schedule()
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) {
                    val capabilities = trackedNetworks[network]
                        ?: manager?.getNetworkCapabilities(network)
                    if (capabilities != null && !isVpn(capabilities)) schedule()
                }
            })
        }
    }

    private fun updateTracked(network: Network, capabilities: NetworkCapabilities) {
        if (isVpn(capabilities) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            trackedNetworks.remove(network)
        } else {
            trackedNetworks[network] = capabilities
        }
    }

    private fun isVpn(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    private fun schedule() {
        pending?.cancel()
        pending = scope.launch {
            if (!waitForUsableNetwork()) return@launch
            // Debounce flapping: act once, after the radio has settled.
            delay(1_500)
            orchestrator.onNetworkChanged()
        }
    }

    /** Returns as soon as the underlying network can carry traffic. */
    private suspend fun waitForUsableNetwork(): Boolean {
        repeat(12) {
            if (hasUsableNetwork(requireValidated = true)) return true
            delay(1_000)
        }
        // Some Android builds never mark a roaming cellular network VALIDATED.
        // After 12 s accept a network that at least advertises INTERNET.
        repeat(6) {
            if (hasUsableNetwork(requireValidated = false)) return true
            delay(1_000)
        }
        return false
    }

    private fun hasUsableNetwork(requireValidated: Boolean): Boolean =
        trackedNetworks.values.any { capabilities ->
            !isVpn(capabilities) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (!requireValidated ||
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }
}
