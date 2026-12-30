// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import android.os.PersistableBundle
import androidx.compose.material3.AlertDialog
import com.mqvpn.app.ui.components.ToggleRow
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
    val hotspot = rememberHotspot()
    var error by remember { mutableStateOf<String?>(null) }
    var removing by rememberSaveable { mutableStateOf(-1) }
    val d = s ?: return
    val slots = d.wgSlots()
    val used = slots.count { !it.empty }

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
            color = c.t2, fontSize = 14.sp, lineHeight = 20.sp,
        )
        ToggleRow("Share the tunnel via WireGuard", null, d.wgEnabled, editable, last = true) { v ->
            settingsVm.update { x ->
                if (!v) x.copy(wgEnabled = false)
                else ensureKeys(x)?.copy(wgEnabled = true).also { if (it == null) error = "This build has no WireGuard support" } ?: x
            }
        }
        error?.let { Text(it, color = c.errText, fontSize = 13.sp) }
        PortField("UDP port", d.wgPort, editable, "The phone listens here; only the devices below can connect") { p ->
            settingsVm.update { it.copy(wgPort = p) }
        }
        val endpoint = hotspot?.firstOrNull()
        HotspotRow(hotspot)

        Text("Devices", color = c.text, fontSize = 16.sp)
        if (used == 0) Text("No devices yet. Add one below.", color = c.t2, fontSize = 14.sp)
        slots.forEachIndexed { i, dev ->
            if (dev.empty) return@forEachIndexed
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
                        Text(dev.name, color = c.text, fontSize = 15.sp)
                        Text("${WgKeys.deviceAddress(i)} · ${WgKeys.deviceAddress6(i)} · $state", color = c.t2, fontSize = 13.sp)
                    }
                    TextButton({ open = if (open == i) -1 else i }) { Text(if (open == i) "Hide" else "Set up", color = c.accent) }
                    TextButton({ removing = i }, enabled = editable) { Text("Remove", color = c.errText) }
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
                        color = c.t2, fontSize = 13.sp, lineHeight = 19.sp,
                    )
                    if (qr != null) {
                        Image(qr.asImageBitmap(), "WireGuard setup code", Modifier.size(260.dp).background(Color.White).padding(8.dp))
                    }
                    Text(conf, color = c.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({
                            // holds the device's private key: keep it out of the clipboard preview
                            val clip = ClipData.newPlainText("WireGuard", conf).apply {
                                description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                            }
                            ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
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
        if (used < 8) {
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
                            (ensureKeys(x) ?: x).withWgDevice(DemoSettings.WgDevice(newName.ifBlank { "Device" }.trim(), priv, pub))
                                .copy(wgEnabled = true)
                        }
                        open = slots.indexOfFirst { it.empty }.let { if (it < 0) slots.size else it }
                        newName = "Tablet"
                    }
                }, enabled = editable) { Text("Add") }
            }
        }
    }
    slots.getOrNull(removing)?.takeIf { !it.empty }?.let { dev ->
        AlertDialog(
            onDismissRequest = { removing = -1 },
            title = { Text("Remove ${dev.name}?") },
            text = { Text("It can no longer use the tunnel. To bring it back, add it again and scan the new code.") },
            confirmButton = {
                TextButton({
                    val slot = removing
                    WgKeys.publicOf(WgKeys.newPrivate())?.let { k -> settingsVm.update { it.withoutWgDevice(slot, k) } }
                    if (open == slot) open = -1
                    removing = -1
                }) { Text("Remove", color = c.errText) }
            },
            dismissButton = { TextButton({ removing = -1 }) { Text("Cancel") } },
        )
    }
}

private fun qrBitmap(text: String): Bitmap? = runCatching {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    val bmp = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565)
    for (y in 0 until m.height) for (x in 0 until m.width)
        bmp.setPixel(x, y, if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    Bitmap.createScaledBitmap(bmp, m.width * 8, m.height * 8, false)
}.getOrNull()
