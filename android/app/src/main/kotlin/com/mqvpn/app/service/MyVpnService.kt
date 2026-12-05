// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.service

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
    }

    override fun onDestroy() {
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
            stopSelf()
            return START_NOT_STICKY
        }

        val restart = intent?.action == MqvpnManager.ACTION_RESTART
        startForeground(
            NOTIFICATION_ID,
            buildNotification(if (restart) "Applying settings…" else "Connecting..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )

        if (restart) restartTunnel(config) else startTunnel(config)
        return START_STICKY
    }

    override fun onCreateTun(info: TunnelInfo, config: MqvpnConfig): ParcelFileDescriptor {
        lastConfig = config
        val builder = Builder()
            .setSession("mqvpn")
            .addAddress(info.assignedIp, info.prefix)
            .setMtu(info.mtu)
            .setBlocking(true)

        builder.addRoute("0.0.0.0", 0)

        val ip6 = info.assignedIp6
        if (info.hasV6 && ip6 != null) {
            builder.addAddress(ip6, info.prefix6)
            builder.addRoute("::", 0)
        } else if (config.killSwitch) {
            builder.addRoute("::", 0)
        }

        config.dnsServers.forEach { builder.addDnsServer(it) }
        for (pkg in config.excludedApps) {
            if (pkg == packageName) continue
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "excluded app $pkg not installed")
            }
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
            // Error details stay visible in the app UI (connect error +
            // event log); an ongoing notification must not outlive the
            // service, so both terminal states remove it. The explicit
            // cancel() covers notifications re-posted via notify(), which
            // can lose their foreground-service association and survive
            // stopForeground (observed on Android 16).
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
        synchronized(liveLock) {
            if (socks != null || cfg.socksPort <= 0) return
            // TCP boost on: CONNECTs go straight into the C core's stream lane
            val lane = cfg.hybridEnabled && cfg.hybridTcpMode != MqvpnConfig.HybridTcpMode.RAW
            socks = SocksServer(this, cfg.socksPort, cfg.socksUser, cfg.socksPass,
                fastLane = if (lane) ::attachSocksClient else null,
                blockQuic = cfg.socksBlockQuic).also { it.start() }
            Log.i(TAG, "SOCKS5 proxy on port ${cfg.socksPort} (tethering interfaces only, native lane=$lane)")
        }
    }

    private fun attachSocksClient(fd: Int, ip: ByteArray, port: Int, onRejected: (Int) -> Unit) =
        attachProxyStream(fd, ip, port, socksReply = true, onRejected = onRejected)

    private fun stopSocks() {
        val s = synchronized(liveLock) { socks.also { socks = null } } ?: return
        s.stop()
        Log.i(TAG, "SOCKS5 proxy stopped")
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
                    if (power?.isInteractive != false) {
                        val text = notificationText(rates, meter.totals)
                        val proxy = socks?.addresses?.takeIf { it.isNotEmpty() }
                            ?.let { "\nSOCKS5 proxy: " + it.joinToString(", ") + (socks?.activeSessions?.takeIf { n -> n > 0 }?.let { n -> " · $n open" } ?: "") +
                                (socks?.laneConnections?.takeIf { n -> n > 0 }?.let { n -> " · $n via C lane" } ?: "") }
                            ?: ""
                        synchronized(liveLock) {
                            if (liveOn) updateNotification(connectedTitle, text.short, text.expanded + proxy, connectedAtMs)
                        }
                    }
                    delay(LIVE_INTERVAL_MS)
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

    private fun updateNotification(title: String, text: String, expanded: String?, sinceMs: Long) {
        getSystemService<NotificationManager>()
            ?.notify(NOTIFICATION_ID, buildNotification(text, title, expanded, sinceMs))
    }

    companion object {
        private const val TAG = "MqvpnService"
        private const val CHANNEL_ID = "mqvpn_vpn"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_DISCONNECT = "com.mqvpn.app.action.DISCONNECT"
        /** Proxy settings changed during a session: restart only the SOCKS server. */
        const val ACTION_UPDATE_PROXY = "com.mqvpn.app.action.UPDATE_PROXY"
        private const val REQUEST_DISCONNECT = 1
        private const val REQUEST_OPEN = 2
        private const val LIVE_INTERVAL_MS = 2_000L
    }
}
