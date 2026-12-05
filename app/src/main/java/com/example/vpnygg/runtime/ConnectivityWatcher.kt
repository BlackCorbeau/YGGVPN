package com.example.vpnygg.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ConnectivityWatcher(
    context: Context,
    private val orchestrator: RuntimeOrchestrator,
    private val scope: CoroutineScope,
) {
    private var pending: Job? = null
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    init {
        runCatching {
            manager?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    schedule()
                }

                override fun onLost(network: Network) {
                    schedule()
                }
            })
        }
    }

    private fun schedule() {
        pending?.cancel()
        pending = scope.launch {
            delay(1_500)
            orchestrator.onNetworkChanged()
        }
    }
}
