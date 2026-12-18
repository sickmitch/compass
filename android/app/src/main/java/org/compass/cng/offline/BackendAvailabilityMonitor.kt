package org.compass.cng.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Only while the activity is visible. A network change interrupts the wait or probe. */
class BackendAvailabilityMonitor(
    context: Context,
    private val availability: BackendAvailability,
    private val probe: suspend () -> Boolean,
) {
    private data class NetworkState(val network: Network, val validated: Boolean = false)

    private val manager = context.getSystemService(ConnectivityManager::class.java)
    // Serialize callbacks and probe results on the main dispatcher. The HTTP probe suspends.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (job != null) return
        val networks = MutableStateFlow(manager.activeNetwork?.let { NetworkState(it) })
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { networks.value = NetworkState(network) }
            }

            override fun onLost(network: Network) {
                scope.launch { networks.update { it?.takeUnless { state -> state.network == network } } }
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                scope.launch {
                    networks.update { if (it?.network == network) it.copy(validated = validated) else it }
                }
            }
        }
        manager.registerDefaultNetworkCallback(listener)
        callback = listener
        job = scope.launch { monitorBackend(networks, availability, probe) }
    }

    fun stop() {
        job?.cancel()
        job = null
        callback?.let(manager::unregisterNetworkCallback)
        callback = null
    }
}

internal suspend fun <T> monitorBackend(
    networks: StateFlow<T?>,
    availability: BackendAvailability,
    probe: suspend () -> Boolean,
) {
    networks.collectLatest { network ->
        availability.networkChanged(network != null)
        // An unvalidated LAN can still reach a self-hosted Compass server.
        if (network == null) return@collectLatest
        while (true) {
            val ready = try {
                withTimeoutOrNull(5_000) { probe() } ?: false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            currentCoroutineContext().ensureActive()
            if (networks.value != network) return@collectLatest
            availability.serverResponded(ready)
            if (ready) withTimeoutOrNull(30_000) { availability.available.first { !it } }
            else delay(5_000)
        }
    }
}
