// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.mqvpn.sdk.core.internal.PathManager
import com.mqvpn.sdk.core.internal.SessionStateMachine
import com.mqvpn.sdk.core.internal.isBackupPath
import com.mqvpn.sdk.core.internal.TunnelCallbacks
import com.mqvpn.sdk.core.model.MqvpnConfig
import com.mqvpn.sdk.core.model.MqvpnError
import com.mqvpn.sdk.core.model.TunnelInfo
import com.mqvpn.sdk.network.NetworkMonitor
import com.mqvpn.sdk.native_.NativeBridge
import com.mqvpn.sdk.network.PathPolicy
import com.mqvpn.sdk.runtime.MqvpnExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.InetAddress

/**
 * One connect's worth of components: the native client, the network monitor
 * and its paths, the TUN, and the state machine. Made by
 * [MqvpnVpnService.startTunnel] and dropped whole, so nothing leaks into the
 * next session. Executor thread only unless a method says otherwise.
 */
internal class Session(
    private val service: MqvpnVpnService,
    private val executor: MqvpnExecutor,
    private val scope: CoroutineScope,
    private val config: MqvpnConfig,
    /** The session this one replaces was connected to the same server. */
    resumed: Boolean = false,
) : TunnelCallbacks {

    private val machine = SessionStateMachine(
        emit = service::emitState,
        stop = { service.stopSession(this) },
        onReconnectScheduled = service::notifyReconnectScheduled,
        resumed = resumed,
        pathCount = { pathManager?.pathCount ?: 1 },
    )

    /** Whether a session with [next] may go on where this one was: connected, same server and key. */
    fun resumesAs(next: MqvpnConfig): Boolean = machine.wasConnected &&
        next.serverAddress == config.serverAddress && next.serverPort == config.serverPort &&
        next.authKey == config.authKey

    // Null until open() built them; open() may fail part way.
    private var tunnel: MqvpnTunnel? = null
    private var monitor: NetworkMonitor? = null
    private var pathManager: PathManager? = null

    // Ours to close; the native reactor reads and writes it (MqvpnTunnel.setTun).
    private var tunPfd: ParcelFileDescriptor? = null
    private var reactorHandle = 0L

    private val statsSampler = StatsSampler(STATS_INTERVAL_MS)
    private var serverWatched = false
    private var lastReorderStatsMs = 0L
    private val quiet = QuietDetector()

    val clientHandle: Long get() = tunnel?.clientHandle ?: 0L

    /**
     * Builds the session; connect() waits for the first network path. False =
     * it failed, reported an Error and released what it built (a half-built
     * session would refuse every later start).
     */
    fun open(reactorHandle: Long): Boolean {
        this.reactorHandle = reactorHandle
        machine.started()
        try {
            val t = MqvpnTunnel.create(config, this, reactorHandle)
            tunnel = t
            val m = NetworkMonitor(
                service,
                PathPolicy(
                    config.wifiPathEnabled,
                    config.cellularPathEnabled,
                    config.ethernetPathEnabled,
                    config.bluetoothPathEnabled,
                ),
                onStrong = { good -> executor.enqueue { t.setAwakeGood(good) } },
            )
            monitor = m
            val pm = PathManager(
                executor, t, m,
                protector = { fd -> service.protect(fd) },
                serverHost = config.serverAddress,
                serverPort = config.serverPort,
                onFatal = { reason ->
                    Log.e(TAG, "ending the session: $reason")
                    service.stopSession(this)
                },
                isBackup = { path -> isBackupPath(config, path) },
                isSleepy = { path -> config.idleSleep && path.type == com.mqvpn.sdk.network.PathType.CELLULAR },
                bindPreferV6 = if (!config.ipv6Transport) null else { net, host, prot ->
                    com.mqvpn.sdk.network.PathBinder.bindAndDetachUdpPreferV6(net, host, prot)
                },
                onServerAddress = { ip ->
                    SessionStore.publish(service) {
                        serverLookup.value = com.mqvpn.sdk.core.model.ServerLookup(ip, failed = ip == null)
                    }
                },
            )
            pathManager = pm
            // a refused network request throws here
            m.start { event -> scope.launch(Dispatchers.IO) { pm.handleEvent(event) } }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "session setup failed", e)
            machine.failed(MqvpnError.Unknown(0, "Could not start the connection: ${e.message}"))
            close()
            return false
        }
    }

    /** One engine-loop tick; stats are sampled, not read per poll (the loop can spin thousands of times a second). */
    fun tick(): Int {
        val t = tunnel ?: return 0
        val result = t.tick()
        val now = SystemClock.elapsedRealtime()
        // the UI divides byte deltas by its own 1 s tick: a coarser sample
        // would alias into alternating zero/double rates
        if (statsSampler.shouldSample(now)) {
            val stats = t.getStats()
            val paths = t.getPaths()
            quiet.onSample(paths.sumOf { it.bytesRx + it.bytesTx })
            SessionStore.publish(service) {
                this.stats.value = stats
                this.paths.value = paths
            }
        }
        if (now - lastReorderStatsMs >= REORDER_STATS_INTERVAL_MS) {
            lastReorderStatsMs = now
            val reorder = t.getReorderStats()
            val negotiated = t.getNegotiated()
            val details = t.getPathDetails()
            val watched = SessionStore.serverStats.subscriptionCount.value > 0
            // the answer to the request of a second ago; for a new collector what is there is older
            val server = if (watched && serverWatched) t.getServerStats() else null
            serverWatched = watched
            if (watched) t.requestServerStats()
            SessionStore.publish(service) {
                reorderStats.value = reorder
                pathDetails.value = details
                serverStats.value = server
                this.negotiated.value = negotiated
            }
        }
        return result
    }

    /** [nextTimerMs, isIdle] for the poller, null before open(). */
    fun interest(): IntArray? = tunnel?.getInterest()?.let {
        val wait = statsSampler.capWait(it.nextTimerMs, SystemClock.elapsedRealtime())
        intArrayOf(wait, if (it.isIdle) 1 else 0)
    }

    /**
     * Budget for the native engine loop (MqvpnConfig.nativeEngineLoop): up to
     * the next stats sample, at most 100 ms; 0 = loop in Kotlin (option off,
     * no TUN attached yet, or nothing moved since the last sample: the Kotlin
     * wait then sleeps until the next timer or packet, where the native loop
     * would come back every 100 ms and keep an idle phone awake).
     */
    fun nativeRunMs(): Int {
        if (tunPfd == null || !config.nativeEngineLoop || quiet.isQuiet) return 0
        return statsSampler.capWait(NATIVE_RUN_MAX_MS, SystemClock.elapsedRealtime())
    }

    /**
     * Takes [network]'s path down and adds it afresh. For a Wi-Fi that Android called
     * validated before its login: every attempt on it failed, the library gave the path
     * up for good, and no network event follows the login. No-op if it is not in use.
     */
    fun admitNetwork(network: android.net.Network) {
        monitor?.admit(network)
    }

    fun renewNetwork(network: android.net.Network) {
        val m = monitor ?: return
        val pm = pathManager ?: return
        scope.launch(Dispatchers.IO) {
            val path = m.activeNetworks[network] ?: return@launch
            Log.i(TAG, "renewing the path on ${path.name}")
            pm.handleEvent(com.mqvpn.sdk.network.NetworkEvent.Lost(path))
            pm.handleEvent(com.mqvpn.sdk.network.NetworkEvent.Available(path))
        }
    }

    fun handleBadFd(handle: Long) {
        pathManager?.handleBadFd(handle)
    }

    /**
     * Tears the session down; called once. The destroy and the fd closes run
     * even if the orderly half throws: as the executor's finalizer, this must
     * leave the reactor holding no path before the poller frees it.
     */
    fun close() {
        machine.tearingDown()
        val t = tunnel
        try {
            monitor?.stop()
            t?.disconnect()
            t?.tick() // send CONNECTION_CLOSE
        } finally {
            try {
                t?.destroy() // reactor: stop polling → harvest → client_destroy → forget
            } finally {
                pathManager?.closeAllFds() // sockets are ours; closed AFTER the destroy
                tunPfd?.close() // so is the TUN: the destroy made the reactor forget it
                SessionStore.publish(service) { resetMetrics() }
                machine.closed()
            }
        }
    }

    // --- TunnelCallbacks (JNI, executor thread) ---

    override fun onNativeTunnelConfigReady(
        assignedIp: ByteArray, prefix: Int,
        assignedIp6: ByteArray?, prefix6: Int,
        serverIp: ByteArray, serverPrefix: Int,
        mtu: Int, hasV6: Boolean,
        hasServerScheduler: Boolean, serverScheduler: Int,
    ) {
        val t = tunnel ?: return
        val info = TunnelInfo(
            assignedIp = formatIp(assignedIp, "0.0.0.0"),
            prefix = prefix,
            serverIp = formatIp(serverIp, "0.0.0.0"),
            serverPrefix = serverPrefix,
            mtu = mtu,
            assignedIp6 = assignedIp6?.let { formatIp(it, "::") },
            prefix6 = prefix6,
            hasV6 = hasV6,
            serverScheduler = if (hasServerScheduler) {
                MqvpnConfig.Scheduler.entries.firstOrNull { it.native == serverScheduler }
            } else null,
            requestedScheduler = config.scheduler.takeIf { config.requestServerScheduler },
            connectedAtMs = System.currentTimeMillis(),
        )

        val pfd = try {
            service.onCreateTun(info, config)
        } catch (e: Exception) {
            Log.e(TAG, "onCreateTun failed", e)
            machine.failed(MqvpnError.TunCreationFailed(e.message ?: "VPN permission denied"))
            executor.enqueue { t.disconnect() }
            return
        }

        // The reactor reads and writes the TUN from here on. On a reconnect
        // this replaces the previous TUN, which is closed only afterwards, so
        // the reactor never holds a closed fd.
        val rc = t.setTun(pfd.fd)
        if (rc != 0) {
            Log.e(TAG, "setTun failed: $rc")
            pfd.close()
            machine.failed(MqvpnError.TunCreationFailed("TUN could not be attached (error $rc)"))
            executor.enqueue { t.disconnect() }
            return
        }
        tunPfd?.close()
        tunPfd = pfd

        machine.connected(info)
    }

    override fun onNativeTunnelClosed(errorCode: Int) = machine.tunnelClosed(errorCode)

    override fun onNativeStateChanged(oldState: Int, newState: Int) = machine.nativeStateChanged(newState)

    override fun onNativePathEvent(pathHandle: Long, newStatus: Int) {
        // Path changes are picked up by the sampled paths in tick()
    }

    override fun onNativeLog(level: Int, message: String) = service.onLog(level, message)

    override fun onNativeReconnectScheduled(delaySec: Int) = machine.reconnectScheduled(delaySec)

    private fun formatIp(bytes: ByteArray, fallback: String): String =
        InetAddress.getByAddress(bytes).hostAddress ?: fallback

    companion object {
        private const val TAG = "MqvpnVpnService" // same logcat tag as before the split
        private const val STATS_INTERVAL_MS = 100L
        private const val NATIVE_RUN_MAX_MS = 100
        private const val REORDER_STATS_INTERVAL_MS = 1000L
    }
}

/** Whether the path counters stood still between the last two stats samples. */
internal class QuietDetector {
    private var last = -1L
    var isQuiet = false
        private set

    fun onSample(totalBytes: Long) {
        isQuiet = totalBytes == last
        last = totalBytes
    }
}

/**
 * Rate-limits stats reads to one per [intervalMs] without losing the last
 * one: a tick that skipped a read leaves a sample due, and the engine's next
 * wait is cut to that sample's time, so a burst that ends between samples
 * still shows its final counters instead of waiting for the next packet.
 */
internal class StatsSampler(private val intervalMs: Long) {
    private var lastMs = 0L
    private var due = false

    fun shouldSample(nowMs: Long): Boolean {
        if (nowMs - lastMs >= intervalMs) {
            lastMs = nowMs
            due = false
            return true
        }
        due = true
        return false
    }

    fun capWait(waitMs: Int, nowMs: Long): Int =
        if (!due) waitMs else minOf(waitMs.toLong(), (lastMs + intervalMs - nowMs).coerceAtLeast(1)).toInt()
}
