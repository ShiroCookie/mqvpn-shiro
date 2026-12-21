// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
