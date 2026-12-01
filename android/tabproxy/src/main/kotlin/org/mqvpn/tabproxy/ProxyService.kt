// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Device-wide VPN whose packets tun2proxy (Rust) turns into connections through
 * the phone's SOCKS5 proxy. Our own app is excluded from the VPN, so
 * tun2proxy's sockets to the phone go out over Wi-Fi directly.
 */
class ProxyService : VpnService() {

    enum class Phase { OFF, STARTING, ON, FAILED }

    data class Status(val phase: Phase, val target: String = "", val message: String = "", val sinceMs: Long = 0)

    companion object {
        private const val TAG = "TabProxy"
        const val ACTION_START = "org.mqvpn.tabproxy.START"
        const val ACTION_STOP = "org.mqvpn.tabproxy.STOP"
        private const val CHANNEL = "proxy"
        private const val NOTIF_ID = 1
        private const val MTU = 1500

        @Volatile
        var status = Status(Phase.OFF)
            private set

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, ProxyService::class.java).setAction(ACTION_START))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ProxyService::class.java).setAction(ACTION_STOP))

        /** IPv4 default gateway of the Wi-Fi (or other non-VPN) network = the phone's hotspot. */
        fun wifiGateway(ctx: Context): Pair<String, IpPrefix?>? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val nets = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                val lp = cm.getLinkProperties(n) ?: return@mapNotNull null
                val prio = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 1
                    else -> 2
                }
                Triple(prio, lp, n)
            }.sortedBy { it.first }
            for ((_, lp, _) in nets) {
                val gw = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway ?: continue
                val subnet = lp.linkAddresses.firstOrNull { it.address is Inet4Address }
                    ?.let { la -> runCatching { IpPrefix(networkOf(la.address, la.prefixLength), la.prefixLength) }.getOrNull() }
                return gw.hostAddress!! to subnet
            }
            return null
        }

        private fun networkOf(a: InetAddress, prefix: Int): InetAddress {
            val b = a.address.copyOf()
            for (i in b.indices) {
                val keep = (prefix - i * 8).coerceIn(0, 8)
                b[i] = (b[i].toInt() and (0xFF shl (8 - keep)) and 0xFF).toByte()
            }
            return InetAddress.getByAddress(b)
        }
    }

    @Volatile
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopProxy()
            return START_NOT_STICKY
        }
        goForeground("Verbinde …")
        if (worker?.isAlive == true) return START_STICKY
        val cfg = ProxyConfig.load(this)
        status = Status(Phase.STARTING, message = "Suche das Handy …")
        worker = Thread({ runProxy(cfg) }, "tabproxy").also { it.start() }
        return START_STICKY
    }

    override fun onRevoke() {
        stopProxy()
        super.onRevoke()
    }

    override fun onDestroy() {
        Native.stop()
        super.onDestroy()
    }

    private fun stopProxy() {
        Native.stop()
        if (worker?.isAlive != true) {
            status = Status(Phase.OFF)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun fail(msg: String) {
        Log.w(TAG, msg)
        status = Status(Phase.FAILED, message = msg)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun runProxy(cfg: ProxyConfig) {
        val gw = wifiGateway(this)
        val host = cfg.host.ifEmpty { gw?.first ?: "" }
        if (host.isEmpty()) return fail("Kein WLAN mit Gateway gefunden – mit dem Hotspot des Handys verbinden.")
        val target = "$host:${cfg.port}"
        status = Status(Phase.STARTING, target, "Prüfe den Proxy auf $target …")
        preflight(host, cfg)?.let { return fail(it) }

        val pfd = try {
            Builder().apply {
                setSession("mqvpn Proxy → $target")
                setMtu(MTU)
                addAddress("10.111.0.2", 24)
                addRoute("0.0.0.0", 0)
                addAddress("fd11:1::2", 64)
                addRoute("::", 0)
                addDnsServer(cfg.dns)
                addDisallowedApplication(packageName)
                // keep the hotspot's own subnet local (printer, other devices)
                if (Build.VERSION.SDK_INT >= 33) gw?.second?.let { runCatching { excludeRoute(it) } }
            }.establish()
        } catch (e: Exception) {
            null
        } ?: return fail("VPN konnte nicht gestartet werden (Berechtigung?)")

        val fd = pfd.detachFd() // tun2proxy owns and closes it
        status = Status(Phase.ON, target, "Alles läuft über das Handy", System.currentTimeMillis())
        goForeground("Alles über $target")
        Log.i(TAG, "running via $target")
        val rc = Native.run(cfg.cliArgs(fd, host), MTU)
        Log.i(TAG, "tun2proxy ended rc=$rc")
        if (status.phase == Phase.ON && rc != 0) {
            fail("Proxy beendet (Code $rc) – Details im Protokoll.")
        } else {
            status = Status(Phase.OFF)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** SOCKS5 greeting + login against the phone; null = fine, else a German message. */
    private fun preflight(host: String, cfg: ProxyConfig): String? {
        val target = "$host:${cfg.port}"
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, cfg.port), 3000)
                s.soTimeout = 3000
                val o = s.getOutputStream()
                val i = java.io.DataInputStream(s.getInputStream())
                val method = if (cfg.user.isNotEmpty()) 2 else 0
                o.write(byteArrayOf(5, 1, method.toByte()))
                val r = ByteArray(2).also { i.readFully(it) }
                if (r[1].toInt() and 0xFF == 0xFF) {
                    return if (method == 0) "Der Proxy auf $target verlangt Benutzer und Passwort – wie in der mqvpn-App eintragen."
                    else "Der Proxy auf $target nimmt keinen Login an."
                }
                if (method == 2) {
                    val u = cfg.user.toByteArray()
                    val p = cfg.pass.toByteArray()
                    o.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                    val a = ByteArray(2).also { i.readFully(it) }
                    if (a[1].toInt() != 0) return "Benutzer oder Passwort falsch (Proxy auf $target)."
                }
                null
            }
        } catch (e: Exception) {
            "Proxy auf $target nicht erreichbar. Läuft mqvpn auf dem Handy mit eingeschaltetem SOCKS5-Proxy?"
        }
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Proxy", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("mqvpn Proxy")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Ausschalten", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }
}
