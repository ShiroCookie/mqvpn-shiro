// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.core.content.getSystemService

/**
 * Binding to the Wi-Fi counts for the whole ":portal" process, but PortalService and
 * PortalActivity (even two of them) can overlap. Only the last user unbinds: otherwise
 * one ending would send the other's page through the VPN. Main thread only.
 */
internal object PortalNet {
    private val users = mutableSetOf<Any>()

    fun acquire(ctx: Context, user: Any, net: Network): Boolean {
        val ok = ctx.getSystemService<ConnectivityManager>()?.bindProcessToNetwork(net) == true
        if (ok) users += user
        return ok
    }

    fun release(ctx: Context, user: Any) {
        if (users.remove(user) && users.isEmpty()) {
            ctx.getSystemService<ConnectivityManager>()?.bindProcessToNetwork(null)
        }
    }

    /** A fixed private DNS server (Android setting), if any: login pages often can't load with it. */
    fun privateDns(ctx: Context, net: Network?): String? {
        if (net == null || Build.VERSION.SDK_INT < 28) return null
        return ctx.getSystemService<ConnectivityManager>()?.getLinkProperties(net)?.privateDnsServerName
    }

    /** A script from the assets with the shared helpers in front. */
    fun script(ctx: Context, name: String): String =
        listOf("portal_dom.js", name).joinToString("\n") { f -> ctx.assets.open(f).bufferedReader().use { it.readText() } }

    /** Logs what can be pressed on the page once its scripts have settled. */
    fun describePage(ctx: Context, web: android.webkit.WebView) =
        web.evaluateJavascript(script(ctx, "portal_describe.js")) { raw ->
            val line = try {
                org.json.JSONTokener(raw).nextValue() as? String
            } catch (_: Exception) {
                null
            }
            if (line != null) PortalLog.add(ctx, "    $line")
        }

    /** Tells the main process (WifiLoginWatcher) that the login worked, and Android to look again. */
    fun loggedIn(ctx: Context, net: Network?) {
        if (net == null) return
        recheck(ctx, net)
        tell(ctx, net, WifiLoginNotice.ACTION_LOGGED_IN)
    }

    /** The auto-login stopped, the login is up to the user (WifiLoginWatcher.gaveUp). */
    fun gaveUp(ctx: Context, net: Network?) {
        if (net != null) tell(ctx, net, WifiLoginNotice.ACTION_GAVE_UP)
    }

    private fun tell(ctx: Context, net: Network, action: String) {
        ctx.sendBroadcast(
            Intent(action).setClass(ctx, WifiLoginReceiver::class.java)
                .putExtra(PortalService.EXTRA_NETWORK, net),
        )
    }

    /**
     * After a login: have Android check the Wi-Fi again now. By itself it only does so
     * every few minutes, and the tunnel uses a Wi-Fi only once Android validated it.
     */
    fun recheck(ctx: Context, net: Network?) {
        if (net == null) return
        try {
            ctx.getSystemService<ConnectivityManager>()?.reportNetworkConnectivity(net, true)
            PortalLog.add(ctx, "  asked Android to check the Wi-Fi again")
        } catch (e: Exception) {
            PortalLog.add(ctx, "  Android re-check failed: $e")
        }
    }
}
