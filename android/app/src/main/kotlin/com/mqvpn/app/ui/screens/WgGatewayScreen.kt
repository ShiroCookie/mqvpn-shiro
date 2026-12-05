// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.service.MyVpnService
import com.mqvpn.app.ui.SettingsViewModel
import com.mqvpn.app.ui.components.DetailScreen
import com.mqvpn.app.ui.theme.LocalMqColors
import com.mqvpn.app.wg.WgKeys
import com.mqvpn.sdk.core.model.MqvpnConfig
import kotlinx.coroutines.delay
import java.net.Inet4Address
import java.net.NetworkInterface

/** WireGuard gateway: devices on the hotspot use the tunnel with a stock WireGuard app. */
@Composable
fun WgGatewayScreen(settingsVm: SettingsViewModel, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val ctx = LocalContext.current
    val s by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    val status by MyVpnService.wgStatus.collectAsStateWithLifecycle()
    var newName by rememberSaveable { mutableStateOf("Tablet") }
    var open by rememberSaveable { mutableStateOf(-1) }
    var hotspot by remember { mutableStateOf(hotspotAddresses(ctx)) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(3000)
            hotspot = hotspotAddresses(ctx)
        }
    }
    val d = s ?: return
    val devices = d.wgDeviceList()

    /** Gateway keys on first use; null = this build has no WireGuard support. */
    fun ensureKeys(x: DemoSettings): DemoSettings? {
        if (x.wgKey.isNotEmpty() && x.wgPub.isNotEmpty()) return x
        val priv = WgKeys.newPrivate()
        val pub = WgKeys.publicOf(priv) ?: return null
        return x.copy(wgKey = priv, wgPub = pub)
    }

    DetailScreen("WireGuard for hotspot devices", onBack) {
        Text(
            "A tablet or laptop on this phone's hotspot installs the normal WireGuard app and scans a code below. " +
                "Everything it sends – IPv4 and IPv6, calls, games, QUIC, ping – then goes through this phone's bonded tunnel, " +
                "no proxy settings needed.",
            color = c.t2, fontSize = 13.sp, lineHeight = 19.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Share the tunnel via WireGuard", color = c.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(d.wgEnabled, { v ->
                settingsVm.update { x ->
                    if (!v) x.copy(wgEnabled = false)
                    else ensureKeys(x)?.copy(wgEnabled = true).also { if (it == null) error = "This build has no WireGuard support" } ?: x
                }
            }, enabled = editable)
        }
        error?.let { Text(it, color = c.red, fontSize = 12.sp) }
        OutlinedTextField(
            value = d.wgPort.toString(),
            onValueChange = { t -> t.toIntOrNull()?.let { p -> settingsVm.update { it.copy(wgPort = p) } } },
            label = { Text("UDP port") },
            isError = !d.wgValid(),
            supportingText = { Text(if (!d.wgValid()) "1024–65535" else "The phone listens here; only the devices below can connect") },
            singleLine = true,
            enabled = editable,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        val endpoint = hotspot.firstOrNull()
        Text(
            if (endpoint != null) "Phone on the hotspot: ${hotspot.joinToString(", ")}"
            else "Turn on the hotspot (or USB tethering) to see the phone's address there",
            color = if (endpoint != null) c.text else c.t2, fontSize = 13.sp,
        )

        Text("Devices", color = c.text, fontSize = 16.sp)
        devices.forEachIndexed { i, dev ->
            val st = status.getOrNull(i)
            val state = when {
                st == null -> if (d.wgEnabled) "not connected yet" else "off"
                st[0] < 0 -> "waiting for the device"
                st[0] <= 180 -> "connected · ↓ ${fmtBytes(st[2])} · ↑ ${fmtBytes(st[1])}"
                else -> "last seen ${st[0] / 60} min ago"
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(dev.name, color = c.text, fontSize = 14.sp)
                        Text("${WgKeys.deviceAddress(i)} · ${WgKeys.deviceAddress6(i)} · $state", color = c.t2, fontSize = 12.sp)
                    }
                    TextButton({ open = if (open == i) -1 else i }) { Text(if (open == i) "Hide" else "Set up", color = c.accent) }
                    TextButton({
                        settingsVm.update { it.withWgDevices(devices.filterIndexed { k, _ -> k != i }) }
                        if (open == i) open = -1
                    }, enabled = editable) { Text("Remove", color = c.red) }
                }
                if (open == i) {
                    val conf = WgKeys.deviceConfig(
                        i, dev.priv, d.wgPub, endpoint ?: "PHONE-IP", d.wgPort,
                        d.toMqvpnConfig().dnsServers.ifEmpty { MqvpnConfig.DEFAULT_DNS },
                    )
                    val qr = remember(conf) { qrBitmap(conf) }
                    Text(
                        "In the WireGuard app: + → Scan from QR code. If the hotspot gets a new address later, " +
                            "edit Endpoint there (or scan again).",
                        color = c.t2, fontSize = 12.sp, lineHeight = 17.sp,
                    )
                    if (qr != null) {
                        Image(qr.asImageBitmap(), "WireGuard setup code", Modifier.size(260.dp).background(Color.White).padding(8.dp))
                    }
                    Text(conf, color = c.text, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({
                            ctx.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("WireGuard", conf))
                        }) { Text("Copy") }
                        OutlinedButton({
                            ctx.startActivity(Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, conf),
                                "WireGuard config",
                            ))
                        }) { Text("Share") }
                    }
                }
            }
        }
        if (devices.size < 8) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = newName, onValueChange = { newName = it }, label = { Text("New device") },
                    singleLine = true, enabled = editable, modifier = Modifier.weight(1f),
                )
                OutlinedButton({
                    val priv = WgKeys.newPrivate()
                    val pub = WgKeys.publicOf(priv)
                    if (pub == null) {
                        error = "This build has no WireGuard support"
                    } else {
                        settingsVm.update { x ->
                            val k = ensureKeys(x) ?: x
                            k.withWgDevices(k.wgDeviceList() + DemoSettings.WgDevice(newName.ifBlank { "Device" }.trim(), priv, pub))
                                .copy(wgEnabled = true)
                        }
                        open = devices.size
                        newName = "Tablet"
                    }
                }, enabled = editable) { Text("Add") }
            }
        }
    }
}

private fun qrBitmap(text: String): Bitmap? = runCatching {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    val bmp = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565)
    for (y in 0 until m.height) for (x in 0 until m.width)
        bmp.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    Bitmap.createScaledBitmap(bmp, m.width * 8, m.height * 8, false)
}.getOrNull()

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
