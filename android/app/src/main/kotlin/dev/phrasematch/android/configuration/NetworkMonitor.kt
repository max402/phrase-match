package dev.phrasematch.android.configuration

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the device currently has *some* usable network.
 *
 *  "Usable" deliberately does not mean "the platform validated a route to
 *  the public internet": a guest Wi-Fi portal or an isolated LAN with the
 *  backend on it is exactly the kind of network the pilot uses, and refusing
 *  it would disable the app for reasons that have nothing to do with whether
 *  the backend can be reached.
 *
 *  The monitor reports state only — it never starts a request. Connectivity
 *  coming back is not a reason to talk to anyone; the user's next action is.
 *  A confirmed transport failure is a [ClientFailure][dev.phrasematch.android.network.ClientFailure]
 *  on the operation that hit it, kept separate from this offline flag. */
interface NetworkMonitor {

    /** True while at least one network is available. */
    val connected: StateFlow<Boolean>
}

/** The [ConnectivityManager]-callback [NetworkMonitor].
 *
 *  It registers one default (capability-unconstrained) network callback, so
 *  every network the device joins — validated or not, internet or
 *  loopback-forwarded — arrives through `onAvailable`, and it counts live
 *  networks: `connected` is true while that count is above zero. An adb
 *  `reverse` tunnel over `127.0.0.1` rides whichever network the emulator
 *  already has, so loopback forwarding never needs a public network of its
 *  own. Nothing inspects `NET_CAPABILITY_VALIDATED`: an unvalidated network
 *  keeps `connected` true, and losing validation is not losing connectivity.
 *
 *  [close] unregisters the callback; the application keeps its own instance
 *  for the life of the process. */
class AndroidNetworkMonitor(context: Context) : NetworkMonitor, AutoCloseable {

    private val connectivityManager: ConnectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val availableNetworks = mutableSetOf<Network>()

    private val _connected = MutableStateFlow(initiallyConnected())

    override val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            publish(network, lost = false)
        }

        override fun onLost(network: Network) {
            publish(network, lost = true)
        }
    }

    init {
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder().build(),
            callback,
        )
    }

    override fun close() {
        connectivityManager.unregisterNetworkCallback(callback)
    }

    private fun initiallyConnected(): Boolean =
        connectivityManager.activeNetwork != null

    private fun publish(network: Network, lost: Boolean) {
        val nowConnected: Boolean = synchronized(availableNetworks) {
            if (lost) availableNetworks.remove(network) else availableNetworks.add(network)
            availableNetworks.isNotEmpty()
        }
        _connected.value = nowConnected
    }
}
