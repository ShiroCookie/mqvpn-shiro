package com.mqvpn.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import com.mqvpn.app.R

/**
 * Wi-Fi login pages (captive portals) while the VPN runs (MqvpnConfig.wifiLoginBypass).
 *
 * The tunnel only uses validated networks, so a hotel Wi-Fi before its login is not a
 * path yet and mqvpn keeps running over mobile data. The login page itself is opened
 * by Android's sign-in app, which binds to the Wi-Fi network; that only works when the
 * app is outside the VPN, so [signInPackages] are excluded from the tunnel. After the
 * login the Wi-Fi becomes validated and the tunnel picks it up as a new path.
 */
internal object WifiLogin {
    private const val TAG = "WifiLogin"

    /** Known sign-in apps (AOSP, Google mainline); others are found via the intent below. */
    private val KNOWN = listOf("com.android.captiveportallogin", "com.google.android.captiveportallogin")

    /** Packages that handle android.net.conn.CAPTIVE_PORTAL, i.e. the system's sign-in app. */
    fun signInPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val found = mutableSetOf<String>()
        try {
            val i = Intent(ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN)
            val list = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(i, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(i, PackageManager.MATCH_ALL)
            }
            list.mapNotNullTo(found) { it.activityInfo?.packageName }
        } catch (e: Exception) {
            Log.w(TAG, "sign-in app lookup failed: $e")
        }
        for (p in KNOWN) {
            try {
                pm.getPackageInfo(p, 0)
                found += p
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return found
    }
}

/** Notifies when a Wi-Fi asks for a login, and again when the login is done. */
internal class WifiLoginWatcher(private val ctx: Context) {
    private val cm = ctx.getSystemService<ConnectivityManager>()
    private val nm = ctx.getSystemService<NotificationManager>()
    private val waiting = mutableSetOf<Network>()
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val portal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            synchronized(waiting) {
                if (portal && waiting.add(network)) {
                    show(needed = true)
                } else if (!portal && validated && waiting.remove(network)) {
                    show(needed = false)
                }
            }
        }

        override fun onLost(network: Network) {
            synchronized(waiting) {
                if (waiting.remove(network) && waiting.isEmpty()) nm?.cancel(NOTIFICATION_ID)
            }
        }
    }

    fun start() {
        if (registered || cm == null) return
        createChannel()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(req, callback)
            registered = true
        } catch (e: Exception) {
            Log.w("WifiLogin", "watch failed: $e")
        }
    }

    fun stop() {
        if (!registered) return
        try {
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        registered = false
        synchronized(waiting) { waiting.clear() }
        nm?.cancel(NOTIFICATION_ID)
    }

    private fun createChannel() {
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Wi-Fi login", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Hotel or train Wi-Fi that needs a login while mqvpn is running"
            },
        )
    }

    private fun show(needed: Boolean) {
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
        if (needed) {
            b.setContentTitle("Wi-Fi needs a login")
                .setContentText("mqvpn stays connected. Tap the Wi-Fi to log in – the login page goes around the VPN.")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "mqvpn stays connected over your other networks. Tap here, then the Wi-Fi " +
                            "(or Android's \"Sign in to network\" notice) to open the login page – it goes around the VPN. " +
                            "After the login the Wi-Fi joins the tunnel by itself.",
                    ),
                )
                .setContentIntent(open)
        } else {
            b.setContentTitle("Wi-Fi login done")
                .setContentText("The Wi-Fi joins the tunnel now.")
                .setTimeoutAfter(15_000)
        }
        try {
            nm?.notify(NOTIFICATION_ID, b.build())
        } catch (e: SecurityException) {
            Log.w("WifiLogin", "no notification permission: $e")
        }
    }

    companion object {
        private const val CHANNEL_ID = "mqvpn_wifi_login"
        private const val NOTIFICATION_ID = 4711
    }
}
