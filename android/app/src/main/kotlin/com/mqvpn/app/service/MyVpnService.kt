// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.service

import com.mqvpn.app.wg.GatewayState
import com.mqvpn.app.data.ConnectGate
import com.mqvpn.app.data.SettingsRepository
import com.mqvpn.app.ui.calm
import com.mqvpn.app.ui.pathsChanged
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import com.mqvpn.app.R
import com.mqvpn.app.proxy.SocksServer
import com.mqvpn.app.wg.WgKeys
import com.mqvpn.sdk.core.MqvpnManager
import com.mqvpn.sdk.core.MqvpnVpnService
import com.mqvpn.sdk.core.model.MqvpnConfig
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.TunnelInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.net.InetAddress

class MyVpnService : MqvpnVpnService() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Guards [liveOn] against the executor thread: once a terminal state has
    // turned it off, no tick may re-post the notification (see onVpnStateChanged).
    private val liveLock = Any()
    private var liveOn = false
    private var liveJob: Job? = null
    private var connectedTitle = ""
    @Volatile private var lastConfig: MqvpnConfig? = null
    private var socks: SocksServer? = null
    private var connectedAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        uiScope.launch { watchWifi() }
    }

    /** A Wi-Fi that carries nothing any more, e.g. after its login ran out: have it checked. */
    private suspend fun watchWifi() {
        val manager = MqvpnManager(this)
        val stall = WifiStall()
        var downSince: Long? = null
        combine(manager.vpnState, manager.paths.calm(urgent = ::pathsChanged)) { s, p -> s to p }.collectLatest { (state, paths) ->
            // again without a change while in doubt: a dead Wi-Fi reports nothing new
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val down = state is MqvpnState.Connecting || state is MqvpnState.Reconnecting
                downSince = if (down) downSince ?: now else null
                val since: Long?
                if (state is MqvpnState.Connected) {
                    val bad = stall.feed(paths, now)
                    val wifi = paths.filter { it.iface.startsWith("wifi") }
                    if (bad.isNotEmpty()) {
                        wifiLogin.stalled(bad, wifi.filter { it.status == WifiStall.CLOSED }.map { it.iface }.toSet())
                    }
                    since = stall.doubtSince
                    if (since == null) wifiLogin.working(wifi.map { it.iface }.toSet())
                } else {
                    since = downSince
                    if (since != null && now - since >= WifiStall.AFTER_MS) wifiLogin.stalled(null)
                }
                if (since == null) break
                delay(if (now - since < 60_000) 4_000 else 30_000)
            }
        }
    }

    private val wifiLogin by lazy {
        WifiLoginWatcher(this, onAdmit = ::admitNetwork, onRenew = ::renewNetwork, onLoggedIn = { net ->
            // not while connecting: the client retries that by itself
            if (MqvpnManager(this).vpnState.value is MqvpnState.Connected) renewNetwork(net)
        })
    }

    override fun onDestroy() {
        wifiLogin.stop()
        stopSocks()
        stopLiveStats()
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            val manager = MqvpnManager(this)
            when (manager.vpnState.value) {
                is MqvpnState.Disconnected, is MqvpnState.Error -> {
                    // stale notification of a session that is already gone
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    getSystemService<NotificationManager>()?.cancel(NOTIFICATION_ID)
                    stopSelf()
                }
                else -> manager.disconnect() // Disconnected then stops the service
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_UPDATE_PROXY) {
            // proxy settings only: no reconnect, just the SOCKS server
            resolveConfig(intent)?.let { cfg ->
                lastConfig = cfg
                stopSocks()
                if (MqvpnManager(this).vpnState.value is MqvpnState.Connected) startSocks()
            }
            return START_STICKY
        }
        val config = resolveConfig(intent) ?: run {
            // "Always-on VPN": Android starts the service itself, without a config
            if (intent?.action == SERVICE_INTERFACE) startFromSettings() else stopSelf()
            return START_NOT_STICKY
        }

        val restart = intent?.action == MqvpnManager.ACTION_RESTART
        startForeground(
            NOTIFICATION_ID,
            buildNotification(if (restart) "Applying settings…" else "Connecting..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )

        // Before the tunnel is up: with only a login Wi-Fi around it could never come up.
        if (config.wifiLoginBypass) wifiLogin.start() else wifiLogin.stop()

        lastConfig = config
        if (restart) restartTunnel(config) else startTunnel(config)
        return START_STICKY
    }

    /** Connects with the saved settings, like the button in the app. */
    private fun startFromSettings() {
        uiScope.launch {
            val app = EntryPointAccessors.fromApplication(applicationContext, AlwaysOnEntry::class.java)
            val cfg = runCatching { app.settings().settings.first().takeIf { it.isValid() }?.toMqvpnConfig() }.getOrNull()
            if (cfg == null || prepare(this@MyVpnService) != null) {
                Log.w(TAG, "always-on: no usable settings")
                stopSelf()
                return@launch
            }
            runCatching { MqvpnManager(this@MyVpnService).connect(cfg, MyVpnService::class.java) }
                .onSuccess { app.gate().setActive(cfg) }
                .onFailure { Log.w(TAG, "always-on: $it"); stopSelf() }
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AlwaysOnEntry {
        fun settings(): SettingsRepository
        fun gate(): ConnectGate
    }

    // Not lastConfig = config here: this runs again on every reconnect with the config the
    // session started with, and would undo proxy settings changed since (ACTION_UPDATE_PROXY).
    override fun onCreateTun(info: TunnelInfo, config: MqvpnConfig): ParcelFileDescriptor {
        val builder = Builder()
            .setSession("mqvpn")
            .addAddress(info.assignedIp, info.prefix)
            .setMtu(info.mtu)

        builder.addRoute("0.0.0.0", 0)

        val ip6 = info.assignedIp6
        if (info.hasV6 && ip6 != null) {
            builder.addAddress(ip6, info.prefix6)
            builder.addRoute("::", 0)
        } else if (blocksIpv6(config, info.mtu)) {
            builder.addRoute("::", 0)
        }

        dnsServers(config, info).forEach { builder.addDnsServer(it) }
        for (pkg in config.excludedApps) {
            if (pkg == packageName) continue
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "excluded app $pkg not installed")
            }
        }
        // Wi-Fi login pages: Android's sign-in app goes around the tunnel (see WifiLogin).
        if (config.wifiLoginBypass) {
            for (pkg in WifiLogin.signInPackages(this) - config.excludedApps.toSet()) {
                try {
                    builder.addDisallowedApplication(pkg)
                    Log.i(TAG, "Wi-Fi sign-in app $pkg bypasses the VPN")
                } catch (e: PackageManager.NameNotFoundException) {
                    Log.w(TAG, "sign-in app $pkg not installed")
                }
            }
            wifiLogin.start()
        } else {
            wifiLogin.stop()
        }
        if (Build.VERSION.SDK_INT >= 33 && config.excludedRoutes.isNotEmpty()) {
            applyExcludedRoutes(builder, info, config.excludedRoutes)
        }

        return builder.establish()
            ?: throw IllegalStateException("VPN permission denied")
    }

    /** Keeps [routes] out of the VPN; the tunnel's own subnets are added back so they stay inside. */
    @RequiresApi(33)
    private fun applyExcludedRoutes(builder: Builder, info: TunnelInfo, routes: List<String>) {
        for (r in routes) {
            try {
                val (ip, len) = r.split('/', limit = 2)
                builder.excludeRoute(IpPrefix(InetAddress.getByName(ip), len.toInt()))
            } catch (e: Exception) {
                Log.w(TAG, "excluded route $r ignored: ${e.message}")
            }
        }
        try {
            builder.addRoute(IpPrefix(InetAddress.getByName(info.assignedIp), info.prefix))
            val ip6 = info.assignedIp6
            if (info.hasV6 && ip6 != null) builder.addRoute(IpPrefix(InetAddress.getByName(ip6), info.prefix6))
        } catch (e: Exception) {
            Log.w(TAG, "tunnel subnet route: ${e.message}")
        }
    }

    override fun onVpnStateChanged(newState: MqvpnState) {
        if (isRestarting && newState is MqvpnState.Disconnected) {
            // a settings restart: the new session follows, keep service and notification
            stopSocks()
            stopLiveStats()
            updateNotification("Applying settings…")
            return
        }
        restartSettled()
        when (newState) {
            is MqvpnState.Connected -> {
                connectedTitle = "Connected: ${newState.tunnelInfo.assignedIp}"
                connectedAtMs = newState.tunnelInfo.connectedAtMs.takeIf { it > 0 } ?: System.currentTimeMillis()
                updateNotification(connectedTitle, "↓ – · ↑ –", null, connectedAtMs)
                startSocks()
                startLiveStats()
            }
            is MqvpnState.Reconnecting -> {
                stopLiveStats()
                updateNotification("Reconnecting...")
            }
            // Both terminal states remove the notification (the app UI shows
            // the error). cancel() too: a notification re-posted via notify()
            // can survive stopForeground (seen on Android 16).
            is MqvpnState.Disconnected,
            is MqvpnState.Error -> {
                stopSocks()
                stopLiveStats()
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService<NotificationManager>()?.cancel(NOTIFICATION_ID)
                stopSelf()
            }
            else -> stopLiveStats()
        }
    }

    override fun onLog(level: Int, message: String) {
        when (level) {
            0 -> Log.d(TAG, message)
            1 -> Log.i(TAG, message)
            2 -> Log.w(TAG, message)
            3 -> Log.e(TAG, message)
        }
    }

    override fun onReconnectScheduled(delaySec: Int) {
        stopLiveStats()
        updateNotification("Reconnecting in ${delaySec}s...")
    }

    // --- Notifications ---

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService<NotificationManager>()?.createNotificationChannel(channel)
    }

    // --- SOCKS5 proxy for tethered devices ---

    /** Any thread; idempotent. Runs while connected (also across reconnects). */
    private fun startSocks() {
        val cfg = lastConfig ?: return
        startWg(cfg)
        synchronized(liveLock) {
            if (socks != null || cfg.socksPort <= 0) return
            // TCP boost on: CONNECTs go straight into the C core's stream lane
            val lane = cfg.hybridEnabled && cfg.hybridTcpMode != MqvpnConfig.HybridTcpMode.RAW
            socks = SocksServer(this, cfg.socksPort, cfg.socksUser, cfg.socksPass,
                fastLane = if (lane) ::attachSocksClient else null,
                blockQuic = cfg.socksBlockQuic,
                nativeUdp = object : com.mqvpn.app.proxy.NativeUdp {
                    override fun attach(fd: Int, clientIp: ByteArray, blockPort: Int, onResult: (Int) -> Unit) =
                        attachUdpAssoc(fd, clientIp, blockPort, onResult)
                    override fun close(id: Int) = closeUdpAssoc(id)
                }).also { it.start() }
            Log.i(TAG, "SOCKS5 + HTTP proxy on port ${cfg.socksPort} (tethering interfaces only, native lane=$lane, native UDP)")
        }
    }

    private fun attachSocksClient(fd: Int, ip: ByteArray, port: Int, http: Boolean, onRejected: (Int) -> Unit) =
        attachProxyStream(fd, ip, port, socksReply = !http, onRejected = onRejected, httpReply = http)

    private fun stopSocks() {
        stopWg()
        val s = synchronized(liveLock) { socks.also { socks = null } } ?: return
        s.stop()
        Log.i(TAG, "SOCKS5 proxy stopped")
    }

    // --- WireGuard gateway for hotspot devices (runs in the C core) ---

    /** By what it was started with: port, key, devices. */
    private val wg = GatewayState<Triple<Int, String, List<String>>>()

    private fun startWg(cfg: MqvpnConfig) {
        if (cfg.wgPort <= 0 || cfg.wgPeers.isEmpty()) return
        val priv = WgKeys.decode(cfg.wgPrivateKey) ?: return
        val pubs = cfg.wgPeers.mapNotNull { WgKeys.decode(it) }
        if (pubs.isEmpty()) return
        val port = cfg.wgPort
        val want = Triple(port, cfg.wgPrivateKey, cfg.wgPeers)
        // It survives a reconnect; a new one would cost the devices their WireGuard session.
        if (!wg.begin(want)) return
        startWgGateway({ openWgSocket(port) }, priv, pubs, WgKeys.NET) { rc ->
            wg.started(want, if (rc == 0) pubs.size else 0)
            if (rc == 0) Log.i(TAG, "WireGuard gateway on UDP $port, ${pubs.size} device(s)")
            else Log.w(TAG, "WireGuard gateway failed to start ($rc)")
        }
    }

    private fun stopWg() {
        if (!wg.stop()) return
        wgStatus.value = emptyList()
        stopWgGateway()
    }

    /** Engine thread: UDP socket on [port] (all addresses), kept out of the VPN. */
    private fun openWgSocket(port: Int): Int {
        val fd = android.system.Os.socket(android.system.OsConstants.AF_INET, android.system.OsConstants.SOCK_DGRAM, 0)
        try {
            ParcelFileDescriptor.dup(fd).use { if (!protect(it.fd)) Log.w(TAG, "WireGuard socket: protect failed") }
            android.system.Os.setsockoptInt(fd, android.system.OsConstants.SOL_SOCKET, android.system.OsConstants.SO_REUSEADDR, 1)
            android.system.Os.bind(fd, java.net.Inet4Address.getByName("0.0.0.0"), port)
            return ParcelFileDescriptor.dup(fd).detachFd()
        } finally {
            runCatching { android.system.Os.close(fd) }
        }
    }

    // --- Live stats in the notification ---

    /** Any thread. Samples every [LIVE_INTERVAL_MS]; posts only while the screen is on. */
    private fun startLiveStats() {
        synchronized(liveLock) {
            liveOn = true
            if (liveJob?.isActive == true) return
            liveJob = uiScope.launch {
                val manager = MqvpnManager(this@MyVpnService)
                val power = getSystemService<PowerManager>()
                val meter = RateMeter()
                while (true) {
                    val paths = manager.paths.value
                    val rates = meter.sample(SystemClock.elapsedRealtimeNanos(), paths)
                    val nWg = wg.devices
                    if (power?.isInteractive != false) {
                        if (nWg > 0) wgPeerInfo(nWg) { wgStatus.value = it }
                        val text = notificationText(rates, meter.totals)
                        val proxy = socks?.addresses?.takeIf { it.isNotEmpty() }
                            ?.let { "\nSOCKS5 proxy: " + it.joinToString(", ") + (socks?.activeSessions?.takeIf { n -> n > 0 }?.let { n -> " · $n open" } ?: "") +
                                (socks?.laneConnections?.takeIf { n -> n > 0 }?.let { n -> " · $n via C lane" } ?: "") +
                                (socks?.httpConnections?.takeIf { n -> n > 0 }?.let { n -> " · $n HTTP" } ?: "") }
                            ?: ""
                        val wg = if (nWg > 0) {
                            val up = wgStatus.value.count { it != null && it[0] in 0..180 }
                            "\nWireGuard: $up device" + (if (up == 1) "" else "s") + " connected"
                        } else ""
                        synchronized(liveLock) {
                            val full = text.expanded + proxy + wg
                            // an idle tunnel shows the same text for minutes
                            if (liveOn && posted != text.short to full) updateNotification(connectedTitle, text.short, full, connectedAtMs)
                        }
                    }
                    delay(LIVE_INTERVAL_MS)
                    // screen off: nobody reads it; keep the totals going, but wake rarely
                    if (!screenOn.value) withTimeoutOrNull(LIVE_SCREEN_OFF_EXTRA_MS) { screenOn.first { it } }
                }
            }
        }
    }

    /** Any thread. After this returns, no tick posts the notification again. */
    private fun stopLiveStats() {
        synchronized(liveLock) {
            liveOn = false
            liveJob?.cancel()
            liveJob = null
        }
    }

    // --- Notifications ---

    private fun buildNotification(
        text: String,
        title: String = getString(R.string.app_name),
        expanded: String? = null,
        sinceMs: Long = 0,
    ): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_vpn)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Disconnect", disconnectIntent())
        openAppIntent()?.let { b.setContentIntent(it) }
        if (expanded != null) b.setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
        if (sinceMs > 0) b.setWhen(sinceMs).setShowWhen(true).setUsesChronometer(true)
        return b.build()
    }

    private fun disconnectIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_DISCONNECT,
        Intent(this, MyVpnService::class.java).setAction(ACTION_DISCONNECT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openAppIntent(): PendingIntent? {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        return PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun updateNotification(text: String) = updateNotification(getString(R.string.app_name), text, null, 0)

    /** What the notification shows now. */
    @Volatile private var posted: Pair<String, String?>? = null

    private fun updateNotification(title: String, text: String, expanded: String?, sinceMs: Long) {
        posted = text to expanded
        getSystemService<NotificationManager>()
            ?.notify(NOTIFICATION_ID, buildNotification(text, title, expanded, sinceMs))
    }

    companion object {
        /**
         * Whether a tunnel without IPv6 still takes the IPv6 default route, so that no IPv6 goes around it.
         * Android blocks a family the VPN has nothing of, but an IPv6 DNS server alone lifts that block.
         *
         * Not below 1280 bytes: Linux has no IPv6 on such an interface, so the route fails, yet it still
         * lifts Android's block, and IPv6 would go around the VPN. Without any IPv6 entry the block holds.
         */
        internal fun blocksIpv6(config: MqvpnConfig, mtu: Int): Boolean =
            mtu >= IPV6_MIN_MTU && (config.killSwitch || config.dnsServers.any { ':' in it })

        /** The DNS servers for this tunnel; no IPv6 ones where they would lift Android's block (see [blocksIpv6]). */
        internal fun dnsServers(config: MqvpnConfig, info: TunnelInfo): List<String> {
            if (info.hasV6 || info.mtu >= IPV6_MIN_MTU) return config.dnsServers
            val v4 = config.dnsServers.filter { ':' !in it }
            // without any, names would be asked outside the tunnel
            return if (v4.isEmpty() && config.dnsServers.isNotEmpty()) MqvpnConfig.DEFAULT_DNS else v4
        }

        private const val IPV6_MIN_MTU = 1280

        private const val TAG = "MqvpnService"
        private const val CHANNEL_ID = "mqvpn_vpn"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_DISCONNECT = "com.mqvpn.app.action.DISCONNECT"
        /** Proxy settings changed during a session: restart only the SOCKS server. */
        const val ACTION_UPDATE_PROXY = "com.mqvpn.app.action.UPDATE_PROXY"

        /** WireGuard gateway devices: {handshake age s (-1 never), rx, tx} each, for the UI. */
        val wgStatus = kotlinx.coroutines.flow.MutableStateFlow<List<LongArray?>>(emptyList())
        private const val REQUEST_DISCONNECT = 1
        private const val REQUEST_OPEN = 2
        private const val LIVE_INTERVAL_MS = 2_000L
        private const val LIVE_SCREEN_OFF_EXTRA_MS = 13_000L
    }
}
