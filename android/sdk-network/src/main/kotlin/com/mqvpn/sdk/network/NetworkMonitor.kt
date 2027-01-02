// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import androidx.core.content.getSystemService
import java.util.concurrent.ConcurrentHashMap

/**
 * Monitors Wi-Fi / cellular / Ethernet / Bluetooth networks via
 * ConnectivityManager. Only NET_CAPABILITY_VALIDATED networks become paths,
 * which skips captive portals.
 *
 * Android keeps a network up only while some request is served by it, and
 * the default request uses one network at a time. So while running, the
 * monitor holds one request per allowed transport: otherwise Ethernet takes
 * Wi-Fi down and a Bluetooth tether never comes up next to Wi-Fi. Paths still
 * come from the listening callback.
 *
 * @param policy Transports that may carry paths. A disallowed transport is
 *   neither held nor announced, even a Bluetooth tether Android connects on
 *   its own.
 * @param onStrong Whether a strong Wi-Fi or an Ethernet is there, on each change.
 */
class NetworkMonitor(
    private val context: Context,
    private val policy: PathPolicy = PathPolicy(),
    private val onStrong: (Boolean) -> Unit = {},
) {

    private val cm = context.getSystemService<ConnectivityManager>()!!

    private val _activeNetworks = ConcurrentHashMap<Network, NetworkPath>()
    val activeNetworks: Map<Network, NetworkPath> get() = _activeNetworks

    // Every network the listener matches, active or not: a network dropped
    // with removeNetwork() is announced again from here.
    private val knownNetworks = ConcurrentHashMap<Network, NetworkPath>()

    private var callback: ConnectivityManager.NetworkCallback? = null
    private val holds = mutableListOf<ConnectivityManager.NetworkCallback>()

    // For admit(): the listener, and the networks used without Android's validation.
    private var listener: ((NetworkEvent) -> Unit)? = null
    private val admitted: MutableSet<Network> = ConcurrentHashMap.newKeySet()
    private var admittedCallback: ConnectivityManager.NetworkCallback? = null

    fun start(listener: (NetworkEvent) -> Unit) {
        this.listener = listener
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()

        val strong = mutableSetOf<Network>() // callback thread only
        fun strong(network: Network, now: Boolean) {
            val was = strong.isNotEmpty()
            if (now) strong += network else strong -= network
            if (strong.isNotEmpty() != was) onStrong(!was)
        }

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                /* capabilities may not be available yet; wait for onCapabilitiesChanged */
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                val type = classifyTransport(capabilities)
                val name = networkName(network, type)
                val metered = !capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                )
                val path = NetworkPath(network, type, name, metered)
                knownNetworks[network] = path
                announce(path)
                val signal = if (Build.VERSION.SDK_INT >= 29) capabilities.signalStrength else Int.MIN_VALUE
                strong(network, policy.allows(type) && isStrong(type, signal, network in strong))
            }

            // A dual-stack network can validate over IPv6 before DHCPv4
            // finishes; an IPv4-only server name resolves only once the IPv4
            // address arrives, and that changes the link properties, not the
            // capabilities. A path whose bind failed is retried from here too.
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                knownNetworks[network]?.let { announce(it) }
            }

            override fun onLost(network: Network) {
                knownNetworks.remove(network)
                strong(network, false)
                val path = _activeNetworks.remove(network) ?: return
                Log.d(TAG, "Lost: $path")
                listener(NetworkEvent.Lost(path))
            }

            private fun announce(path: NetworkPath) {
                if (!policy.allows(path.type)) return
                val isNew = _activeNetworks.put(path.network, path) == null
                if (isNew) {
                    Log.d(TAG, "Available: $path")
                    listener(NetworkEvent.Available(path))
                }
            }
        }

        // Each callback is recorded only once registered: when a registration
        // throws, stop() releases exactly the ones that went through.
        cm.registerNetworkCallback(request, cb)
        callback = cb

        for (transport in holdTransports(policy)) {
            val hold = ConnectivityManager.NetworkCallback()
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(transport)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                hold,
            )
            holds += hold
        }
    }

    /**
     * Use [network] as a path although it is not VALIDATED: the caller knows it is open
     * (a Wi-Fi after its login that Android has not checked again). Gone with the network.
     */
    @Synchronized
    fun admit(network: Network) {
        val notify = listener ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        val type = classifyTransport(caps)
        if (!policy.allows(type) || _activeNetworks.containsKey(network)) return
        if (admittedCallback == null) {
            // the listening callback only knows validated networks, it would miss the loss
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (!admitted.remove(network)) return
                    val path = _activeNetworks.remove(network) ?: return
                    notify(NetworkEvent.Lost(path))
                }
            }
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb,
            )
            admittedCallback = cb
        }
        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val path = NetworkPath(network, type, networkName(network, type), metered)
        admitted += network
        if (_activeNetworks.putIfAbsent(network, path) == null) {
            Log.i(TAG, "Admitted without validation: $path")
            notify(NetworkEvent.Available(path))
        }
    }

    /** Remove a network so the next capability or link-property update treats it as new. */
    fun removeNetwork(network: Network) {
        _activeNetworks.remove(network)
    }

    @Synchronized
    fun stop() {
        listener = null
        admittedCallback?.let { cm.unregisterNetworkCallback(it) }
        admittedCallback = null
        admitted.clear()
        callback?.let { cm.unregisterNetworkCallback(it) }
        callback = null
        holds.forEach { cm.unregisterNetworkCallback(it) }
        holds.clear()
        _activeNetworks.clear()
        knownNetworks.clear()
    }

    companion object {
        private const val TAG = "NetworkMonitor"

        internal fun classifyTransport(caps: NetworkCapabilities): PathType = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PathType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PathType.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> PathType.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> PathType.BLUETOOTH
            else -> PathType.OTHER
        }

        /**
         * Strong enough to carry an idle connection alone. [signal] in dBm, unknown = weak. Once
         * strong ([was]) it may get a bit weaker, so that it does not flip all the time.
         */
        internal fun isStrong(type: PathType, signal: Int, was: Boolean): Boolean = when (type) {
            PathType.ETHERNET -> true
            PathType.WIFI -> signal < 0 && signal >= if (was) -73 else -67
            else -> false
        }

        /** Transports of the [policy] whose network is held while the monitor runs. */
        internal fun holdTransports(policy: PathPolicy): List<Int> = buildList {
            if (policy.wifi) add(NetworkCapabilities.TRANSPORT_WIFI)
            if (policy.cellular) add(NetworkCapabilities.TRANSPORT_CELLULAR)
            if (policy.ethernet) add(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (policy.bluetooth) add(NetworkCapabilities.TRANSPORT_BLUETOOTH)
        }

        fun networkName(network: Network, type: PathType): String =
            "${type.name.lowercase()}-${network.networkHandle and 0xFFF}"
    }
}
