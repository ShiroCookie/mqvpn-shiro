// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.mqvpn.sdk.core.model.MqvpnConfig
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.TunnelInfo
import com.mqvpn.sdk.runtime.MqvpnPoller
import com.mqvpn.sdk.native_.NativeBridge
import com.mqvpn.sdk.runtime.NativeReactorWaiter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Abstract VPN service base class for mqvpn Android SDK.
 *
 * Subclasses implement [onCreateTun] and [onVpnStateChanged], and start a
 * session from onStartCommand with [resolveConfig] and [startTunnel].
 * The SDK manages all internal components (executor, tunnel, I/O, paths);
 * one connect's worth of them is a [Session].
 *
 * Thread safety: All JNI calls are serialized on the executor thread.
 * [onCreateTun] is called from the executor thread (NOT the UI thread).
 */
abstract class MqvpnVpnService : VpnService() {

    /** The native reactor (poll loop + path table); lives as long as the service. */
    private lateinit var waiter: NativeReactorWaiter
    private lateinit var executor: MqvpnPoller
    private var session: Session? = null // executor thread only
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Screen state for the native idle sleep and the wake-up probe. */
    private val _screenOn = MutableStateFlow(true)
    protected val screenOn: StateFlow<Boolean> = _screenOn
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = when (intent.action) {
                Intent.ACTION_SCREEN_ON -> true
                Intent.ACTION_SCREEN_OFF -> false
                else -> return
            }
            _screenOn.value = on
            executor.enqueue { pushScreenState() }
        }
    }

    /** Engine thread: tell the running session's client the screen state. */
    private fun pushScreenState() {
        val c = session?.clientHandle ?: 0L
        if (c != 0L) NativeBridge.clientSetScreenOn(c, screenOn.value)
    }

    /** See [MqvpnManager.holdPath]. */
    internal fun holdPath(handle: Long, holdMs: Int) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            val rc = if (c == 0L) -1 else NativeBridge.clientHoldPath(c, handle, holdMs)
            if (rc != 0) Log.w(TAG, "hold path $handle for $holdMs ms: $rc")
        }
    }

    // --- Lifecycle ---

    override fun onCreate() {
        super.onCreate()
        waiter = NativeReactorWaiter()
        executor = MqvpnPoller(waiter,
            tickFn = { session?.tick() ?: 0 },
            // No session: idle — the engine thread waits up to 25 s for the
            // next enqueue instead of spinning a 1 ms poll() a thousand times a second.
            interestFn = { session?.interest() ?: intArrayOf(25_000, 1) },
            clientFn = { session?.clientHandle ?: 0L },
            onBadFd = { handle -> session?.handleBadFd(handle) },
            nativeRunMsFn = { session?.nativeRunMs() ?: 0 })
        executor.start()
        _screenOn.value = getSystemService(PowerManager::class.java)?.isInteractive != false
        runCatching {
            ContextCompat.registerReceiver(this, screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        SessionStore.claim(this)
        SessionStore.service = this
    }

    // Shutdown is atomic with the task queue: cleanup() is the LAST task the
    // engine thread runs (nothing can follow it), later tasks are refused, and
    // the thread frees the reactor itself; stop() waits at most 2 s.
    override fun onDestroy() {
        if (SessionStore.service === this) SessionStore.service = null
        runCatching { unregisterReceiver(screenReceiver) }
        executor.stop { cleanup() }
        SessionStore.retire(this) // after the join: a timed-out teardown writes nothing more
        scope.cancel()
        prefs().edit().remove(KEY_CONFIG_JSON).apply()
        super.onDestroy()
    }

    override fun onRevoke() {
        executor.stop { cleanup() }
        scope.cancel()
        stopSelf()
    }

    // --- Public API ---

    /**
     * The config this start is for: the one [MqvpnManager.connect] sent, else
     * (a START_STICKY restart after the process died) the last one started.
     * Each start persists its config for that restart; onDestroy forgets it.
     * Null = nothing to start: stop the service.
     */
    protected fun resolveConfig(intent: Intent?): MqvpnConfig? {
        val json = intent?.getStringExtra(MqvpnManager.EXTRA_CONFIG_JSON)
            ?: prefs().getString(KEY_CONFIG_JSON, null)
            ?: return null
        val config = try {
            MqvpnConfig.fromJson(json)
        } catch (e: Exception) {
            Log.e(TAG, "unreadable config") // not the throwable: its message can quote the JSON
            return null
        }
        prefs().edit().putString(KEY_CONFIG_JSON, json).apply()
        return config
    }

    /**
     * Start VPN tunnel. Called from app code.
     * connect() is deferred until first network path is available.
     */
    protected fun startTunnel(config: MqvpnConfig) {
        executor.enqueue {
            // A re-delivered start intent (START_STICKY) must not stack a
            // second client on the reactor's table — nor replace the running
            // session's config (onCreateTun reads it on the next config-ready).
            if (session != null) {
                Log.w(TAG, "startTunnel: a session is already running")
                return@enqueue
            }
            // the native TUN path also drops the loop's 1 ms floor for due timers
            executor.minWaitMs = 0 // the reactor reads the TUN itself (upstream #634)
            // this block runs on the engine thread: the priority applies to it
            runCatching {
                android.os.Process.setThreadPriority(
                    if (config.engineHighPriority) android.os.Process.THREAD_PRIORITY_AUDIO
                    else android.os.Process.THREAD_PRIORITY_DEFAULT)
            }
            val s = Session(this, executor, scope, config, resumed = resumeNext)
            resumeNext = false
            session = s
            if (!s.open(waiter.reactorHandle)) session = null
            else pushScreenState()
        }
    }

    /**
     * True from a [restartTunnel] until the new session reports its first
     * state: the Disconnected in between is a restart, not the end, so the
     * service must keep running (and its notification).
     */
    @Volatile
    var isRestarting = false
        private set

    /** Engine thread: the next session continues a connected one, so it keeps reconnecting. */
    private var resumeNext = false

    /** Ends the running session (if any) and starts one with [config] on the engine thread. */
    protected fun restartTunnel(config: MqvpnConfig) {
        executor.enqueue {
            if (session != null) {
                isRestarting = true
                resumeNext = session?.resumesAs(config) == true
                cleanup()
            }
        }
        startTunnel(config)
    }

    /** Call from onVpnStateChanged for every state except the restart's Disconnected. */
    protected fun restartSettled() {
        isRestarting = false
    }

    /**
     * Relays an accepted proxy client socket straight through the tunnel's
     * TCP stream lane (no TUN, no kernel TCP): the native side opens a
     * mqvpn-tcp stream to [ip]:[port] and, with [socksReply], answers the
     * SOCKS5 CONNECT once the server accepted. [fd] is a detached descriptor;
     * on success the library owns and closes it. When the lane is not
     * available (no tunnel, TCP boost off) [onRejected] gets [fd] back on the
     * engine thread — hand it to a blocking fallback elsewhere, never relay
     * on that thread.
     */
    fun attachProxyStream(
        fd: Int, ip: ByteArray, port: Int, socksReply: Boolean, onRejected: (Int) -> Unit,
        httpReply: Boolean = false,
    ) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            val flags = when {
                socksReply -> NativeBridge.STREAM_SOCKS5_REPLY
                httpReply -> NativeBridge.STREAM_HTTP_REPLY
                else -> 0
            }
            val rc = if (c == 0L) -1 else NativeBridge.clientStreamAttach(c, fd, ip, port, flags)
            if (rc != 0) onRejected(fd)
        }
    }

    /**
     * WireGuard gateway: devices with the given public keys (32 bytes each)
     * may use this tunnel via a stock WireGuard app, as .(2+i) of [net] (a
     * /24 in host order, e.g. 0x0A424200 = 10.66.66.0). [openFd] runs on the
     * engine thread after any previous gateway is stopped (so its port is
     * free) and returns a bound, protected UDP socket the gateway takes over,
     * or -1. [onResult] gets 0 or an error. Call again after a new session.
     */
    fun startWgGateway(openFd: () -> Int, priv: ByteArray, pubs: List<ByteArray>, net: Int, onResult: (Int) -> Unit) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            if (c == 0L || pubs.isEmpty()) {
                onResult(-1)
                return@enqueue
            }
            NativeBridge.clientWgStop(c)
            val fd = runCatching { openFd() }.getOrDefault(-1)
            if (fd < 0) {
                onResult(-2)
                return@enqueue
            }
            val all = ByteArray(pubs.size * 32).also { a -> pubs.forEachIndexed { i, k -> k.copyInto(a, i * 32) } }
            val rc = NativeBridge.clientWgStart(c, fd, priv, all, net)
            if (rc != 0) runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            onResult(rc)
        }
    }

    /**
     * SOCKS5 UDP association in C: [fd] (bound, protected UDP socket; taken
     * over) relays datagrams from [clientIp] (4 bytes) into the tunnel.
     * [onResult]: the association id (≥ 0), or < 0 (fd closed; relay it in
     * Kotlin instead).
     */
    fun attachUdpAssoc(fd: Int, clientIp: ByteArray, blockPort: Int, onResult: (Int) -> Unit) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            if (c == 0L) {
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                onResult(-1)
            } else {
                onResult(NativeBridge.clientUdpAssocAttach(c, fd, clientIp, blockPort))
            }
        }
    }

    /** Use [network] although Android has not validated it (see NetworkMonitor.admit). */
    fun admitNetwork(network: android.net.Network) {
        executor.enqueue { session?.admitNetwork(network) }
    }

    /** After a login on [network]: add its path afresh (see Session.renewNetwork). */
    fun renewNetwork(network: android.net.Network) {
        executor.enqueue { session?.renewNetwork(network) }
    }

    fun closeUdpAssoc(id: Int) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            if (c != 0L) NativeBridge.clientUdpAssocClose(c, id)
        }
    }

    fun stopWgGateway() {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            if (c != 0L) NativeBridge.clientWgStop(c)
        }
    }

    /** Per device {handshake age s (-1 never), rx, tx}; null entries = unknown. */
    fun wgPeerInfo(count: Int, onResult: (List<LongArray?>) -> Unit) {
        executor.enqueue {
            val c = session?.clientHandle ?: 0L
            onResult((0 until count).map { if (c == 0L) null else NativeBridge.clientWgPeerInfo(c, it) })
        }
    }

    /**
     * Stop VPN tunnel. Called by [MqvpnManager.disconnect].
     * Do NOT call from onDestroy — cleanup runs automatically.
     */
    internal open fun stopTunnel() {
        executor.enqueue { cleanup() }
    }

    /** Ends [s] if it is still the running session (a late request from an old one is moot). */
    internal fun stopSession(s: Session) {
        executor.enqueue { if (session === s) cleanup() }
    }

    // --- Internal cleanup (idempotent) ---

    private fun cleanup() {
        val s = session ?: return // already cleaned up
        session = null
        s.close()
    }

    /**
     * Emit state to the store (StateFlow → UI) and the app callback; executor
     * thread only. A retired service reaches neither: its callback would
     * stop the replacement's notification (the app's IDs are shared).
     */
    internal fun emitState(newState: MqvpnState) {
        SessionStore.publish(this) {
            state.value = newState
            onVpnStateChanged(newState)
        }
    }

    internal fun notifyReconnectScheduled(delaySec: Int) {
        SessionStore.publish(this) { onReconnectScheduled(delaySec) }
    }

    // --- Abstract methods (app implements) ---

    /**
     * Create TUN device using VpnService.Builder.
     *
     * Called from the executor thread (NOT the UI thread).
     * Called once per connection, and again on reconnect.
     *
     * The SDK owns the returned descriptor: it switches it to non-blocking,
     * reads and writes it on the executor thread, and closes it when done.
     * Do not read, write or close it from the app.
     *
     * @return ParcelFileDescriptor for the TUN device.
     * @throws Exception if TUN creation fails (triggers Error state).
     */
    abstract fun onCreateTun(info: TunnelInfo, config: MqvpnConfig): ParcelFileDescriptor

    /**
     * State change notification. Update UI from here. Runs on the executor
     * thread under the state store's lock (as does [onReconnectScheduled]):
     * keep it short and never wait on the main thread from it.
     */
    abstract fun onVpnStateChanged(newState: MqvpnState)

    // --- Optional callbacks ---

    open fun onLog(level: Int, message: String) {}
    open fun onReconnectScheduled(delaySec: Int) {}

    private fun prefs() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    companion object {
        private const val TAG = "MqvpnVpnService"

        // the app's names from before the SDK owned the restart config
        private const val PREFS_NAME = "mqvpn_service"
        private const val KEY_CONFIG_JSON = "config_json"
    }
}
