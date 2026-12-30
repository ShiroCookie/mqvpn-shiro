// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mqvpn.app.ui.components.LinkText
import com.mqvpn.app.ui.theme.LocalMqColors
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The phone's addresses on its hotspot, empty = off, null = not looked yet. Looks only while shown. */
@Composable
internal fun rememberHotspot(): List<String>? {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var hotspot by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                hotspot = withContext(Dispatchers.IO) { runCatching { hotspotAddresses(ctx) }.getOrDefault(emptyList()) }
                delay(3_000)
            }
        }
    }
    return hotspot
}

/**
 * Whether the hotspot is on, and the way to its switch. Android lets only system apps turn it on
 * (TetheringManager wants TETHER_PRIVILEGED), so the button opens Android's own page.
 */
@Composable
internal fun HotspotRow(hotspot: List<String>?, modifier: Modifier = Modifier) {
    val c = LocalMqColors.current
    val ctx = LocalContext.current
    MqCard(modifier, PaddingValues(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Hotspot", color = c.text, fontSize = 15.sp)
                Text(
                    when {
                        hotspot == null -> "…"
                        hotspot.isEmpty() -> "Off"
                        else -> "On · this phone is ${hotspot.joinToString(", ")}"
                    },
                    color = if (hotspot.isNullOrEmpty()) c.t2 else c.okText, fontSize = 13.sp,
                )
            }
            LinkText(if (hotspot?.isEmpty() == true) "Turn on…" else "Settings") { openHotspotSettings(ctx) }
        }
    }
}

private fun openHotspotSettings(ctx: Context) {
    // no public action for this page; the last one exists on every phone
    val tries = listOf(
        Intent("android.settings.TETHER_SETTINGS"),
        Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
        Intent(Settings.ACTION_WIRELESS_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (i in tries) {
        try {
            ctx.startActivity(i)
            return
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) { // the page exists, but is not exported
        }
    }
}

/** IPv4 addresses of this phone on its hotspot / USB tethering (not on networks it joined). */
private fun hotspotAddresses(ctx: Context): List<String> {
    val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
    val own = HashSet<String>()
    @Suppress("DEPRECATION")
    for (n in cm.allNetworks) {
        val lp = cm.getLinkProperties(n) ?: continue
        val caps = cm.getNetworkCapabilities(n)
        if (caps != null && android.os.Build.VERSION.SDK_INT >= 35 &&
            caps.hasCapability(36)) continue // NET_CAPABILITY_LOCAL_NETWORK: hotspot on Android 15+
        lp.interfaceName?.let { own += it }
    }
    val out = ArrayList<String>()
    for (ni in runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return out) {
        val name = ni.name
        if (!ni.isUp || ni.isLoopback || name in own || name.startsWith("tun") || name.startsWith("rmnet") ||
            name.startsWith("dummy") || name.startsWith("p2p")) continue
        for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) out += a.hostAddress!!
    }
    return out
}
