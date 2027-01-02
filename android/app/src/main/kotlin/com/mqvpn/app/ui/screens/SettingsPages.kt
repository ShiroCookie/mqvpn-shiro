// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.semantics.Role
import com.mqvpn.app.data.DemoSettings
import androidx.compose.runtime.remember
import com.mqvpn.sdk.core.model.MqvpnConfig

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mqvpn.app.data.recommended
import com.mqvpn.app.ui.LogEvent
import com.mqvpn.app.ui.MqvpnViewModel
import com.mqvpn.app.ui.SettingsViewModel
import com.mqvpn.app.ui.components.DetailScreen
import com.mqvpn.app.ui.components.Hairline
import com.mqvpn.app.ui.components.SectionLabel
import com.mqvpn.app.ui.components.ToggleRow
import com.mqvpn.app.ui.eventText
import com.mqvpn.app.ui.theme.LocalMqColors
import com.mqvpn.app.ui.theme.MqColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The settings pages behind "More" on the Settings tab.

@Composable
fun HotspotScreen(settingsVm: SettingsViewModel, onNavigate: (String) -> Unit, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    val s = draft ?: return
    DetailScreen("Hotspot devices", onBack) {
        Text(
            "Devices on this phone's hotspot or USB tethering don't use the VPN by themselves. WireGuard carries everything they do; " +
                "the proxy is for devices that can't install an app.",
            color = c.t2, fontSize = 14.sp, lineHeight = 20.sp,
        )
        HotspotRow(rememberHotspot())
        MqCard(padding = PaddingValuesRows) {
            Column {
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { onNavigate("wgGateway") }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("WireGuard for hotspot devices", color = c.text, fontSize = 15.sp)
                        val n = s.wgDeviceList().size
                        Text(
                            if (!s.wgEnabled) "Off – a tablet uses the tunnel with the WireGuard app, calls and all"
                            else "On · $n device" + (if (n == 1) "" else "s") + " · UDP ${s.wgPort}",
                            color = c.t2, fontSize = 13.sp,
                        )
                    }
                    Text("›", color = c.t2, fontSize = 18.sp)
                }
                Hairline()
                ToggleRow(
                    "Proxy for hotspot devices (SOCKS5 + HTTP)",
                    "For hotspot and USB devices that only have a browser or a Wi-Fi proxy setting: SOCKS5 and HTTP on the same port and login. Not reachable from the Wi-Fi this phone joined.",
                    s.socksEnabled, editable, last = !s.socksEnabled,
                ) { v -> settingsVm.update { it.copy(socksEnabled = v) } }
                if (s.socksEnabled) {
                    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PortField("Port", s.socksPort, editable) { p -> settingsVm.update { it.copy(socksPort = p) } }
                        OutlinedTextField(
                            value = s.socksUser,
                            onValueChange = { t -> settingsVm.update { it.copy(socksUser = t) } },
                            label = { Text("Username") },
                            isError = s.socksUser.isBlank(),
                            singleLine = true, enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = s.socksPass,
                            onValueChange = { t -> settingsVm.update { it.copy(socksPass = t) } },
                            label = { Text("Password") },
                            isError = s.socksPass.length < 4,
                            supportingText = { Text("Required (at least 4 characters). The address appears in the notification once the hotspot is on.") },
                            singleLine = true, enabled = editable,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    ToggleRow(
                        "Send QUIC over TCP",
                        "Browsers and apps fall back to TCP, which is faster here. Turn off if a video call or game misbehaves.",
                        s.socksBlockQuic, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(socksBlockQuic = v) } }
                }
            }
        }
    }
}

@Composable
fun WifiLoginScreen(settingsVm: SettingsViewModel, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    val s = draft ?: return
    DetailScreen("Wi-Fi login pages", onBack) {
        MqCard(padding = PaddingValuesRows) {
            Column {
                ToggleRow(
                    "Wi-Fi login pages bypass the VPN",
                    "Log in to hotel or train Wi-Fi without stopping mqvpn: the tunnel stays on mobile data and adds the Wi-Fi after the login. You get a notice when a login is needed",
                    s.wifiLoginBypass, editable, last = true,
                ) { v -> settingsVm.update { it.copy(wifiLoginBypass = v) } }
            }
        }
        if (s.wifiLoginBypass) MqCard(padding = PaddingValuesRows) {
            Column { WifiAutoAcceptRows(editable) }
        }
    }
}

@Composable
fun NetworkScreen(settingsVm: SettingsViewModel, onNavigate: (String) -> Unit, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    val s = draft ?: return
    DetailScreen("Network", onBack) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("DNS")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        OutlinedTextField(
                            value = s.dnsServers,
                            onValueChange = { t -> settingsVm.update { it.copy(dnsServers = t) } },
                            label = { Text("DNS servers") },
                            placeholder = { Text(MqvpnConfig.DEFAULT_DNS.joinToString(", ")) },
                            isError = !s.dnsServersValid(),
                            supportingText = {
                                Text(
                                    if (!s.dnsServersValid()) "Up to 4 IP addresses, separated by commas"
                                    else "Used while connected, e.g. your home router to resolve local names. Empty = ${MqvpnConfig.DEFAULT_DNS.joinToString(", ")}",
                                )
                            },
                            singleLine = true,
                            enabled = editable,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Past the VPN")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().clickable { onNavigate("appsBypass") }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Apps that bypass the VPN", color = c.text, fontSize = 14.sp)
                            val n = s.excludedAppSet().size
                            Text(if (n == 0) "None – e.g. Android Auto" else "$n app" + (if (n == 1) "" else "s"), color = c.t2, fontSize = 13.sp)
                        }
                        Text("›", color = c.t2, fontSize = 18.sp)
                    }
                    Hairline()
                    Column(Modifier.padding(vertical = 8.dp)) {
                        OutlinedTextField(
                            value = s.excludedRoutes,
                            onValueChange = { t -> settingsVm.update { it.copy(excludedRoutes = t) } },
                            label = { Text("Networks that bypass the VPN") },
                            placeholder = { Text("e.g. ${DemoSettings.HOTSPOT_PRESET}") },
                            isError = !s.excludedRoutesValid(),
                            supportingText = {
                                Text(
                                    when {
                                        !s.excludedRoutesValid() -> "Networks as a.b.c.d/n, separated by commas"
                                        android.os.Build.VERSION.SDK_INT < 33 -> "Needs Android 13 or newer"
                                        else -> "Hotspot and USB devices can reach apps on this phone (e.g. a proxy). Their internet still goes through the VPN."
                                    },
                                )
                            },
                            singleLine = true,
                            enabled = editable,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (s.excludedRoutes.isBlank()) {
                            TextButton({ settingsVm.update { it.copy(excludedRoutes = DemoSettings.HOTSPOT_PRESET) } }, enabled = editable) {
                                Text("Use hotspot preset (${DemoSettings.HOTSPOT_PRESET})", color = c.accent, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Server connection")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    ToggleRow(
                        "Prefer IPv6 to the server",
                        "Uses IPv6 where the network has it (mostly mobile data), else IPv4. The server needs an AAAA record and Listen = [::]:port",
                        s.ipv6Transport, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(ipv6Transport = v) } }
                }
            }
        }
    }
}

@Composable
fun AdvancedScreen(vm: MqvpnViewModel, settingsVm: SettingsViewModel, onNavigate: (String) -> Unit, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    val errors by settingsVm.fieldErrors.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()
    var expOpen by rememberSaveable { mutableStateOf(false) }
    var logOpen by rememberSaveable { mutableStateOf(false) }
    val s = draft ?: return
    DetailScreen("Advanced", onBack) {
        Text(
            "The recommended settings already take care of these. Each session in Stats notes what was on, so you can compare.",
            color = c.t2, fontSize = 14.sp, lineHeight = 20.sp,
        )
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Bonding")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    ToggleRow(
                        "TCP boost",
                        "Carry TCP over its own lane — " + s.hybridTcpModeEnum().name.lowercase().replaceFirstChar(Char::uppercase),
                        s.hybridEnabled, editable, last = false, onOpen = { onNavigate("hybridDetail") },
                    ) { v -> settingsVm.update { it.copy(hybridEnabled = v) } }
                    ToggleRow(
                        "Smooth out packet order",
                        "Re-order packets that arrive mixed-up across connections" +
                            s.reorderPorts.trim().takeIf { it.isNotEmpty() }
                                ?.let { " (UDP port${if (',' in it) "s" else ""} $it)" }.orEmpty(),
                        s.reorderEnabled, editable, last = false, onOpen = { onNavigate("reorderDetail") },
                    ) { v -> settingsVm.update { it.copy(reorderEnabled = v) } }
                    errors["reorderPorts"]?.let { Text(it, color = c.errText, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp)) }
                    ToggleRow(
                        "Park a misbehaving connection",
                        "A connection that turns much slower or stops delivering (e.g. busy hotel Wi-Fi) pauses for 10–60 s, then gets another try",
                        s.pathHealth, editable, last = false,
                    ) { v -> settingsVm.update { it.copy(pathHealth = v) } }
                    ToggleRow(
                        "Keep speed despite packet loss",
                        "Wi-Fi and mobile data lose packets without being full. Off: slows down on every loss. Downloads need server 1.7.2 or newer",
                        s.lossTolerant || s.bbr3, editable && !s.bbr3, last = false,
                    ) { v -> settingsVm.update { it.copy(lossTolerant = v) } }
                    ToggleRow(
                        "Copy call and DNS packets",
                        "Sends the small packets of calls, games and DNS on every connection, so a hiccup on one isn't heard (upload only, a few kbit/s extra)",
                        s.smallUdpCopies, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(smallUdpCopies = v) } }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Battery and applying")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    ToggleRow(
                        "Let mobile data sleep",
                        "Saves battery: mobile data rests after 2 idle minutes while Wi-Fi is strong, with a weaker Wi-Fi only with the screen off. Under load both work, in the background too",
                        s.idleSleep, editable, last = false,
                    ) { v -> settingsVm.update { it.copy(idleSleep = v) } }
                    ToggleRow(
                        "Apply changes automatically",
                        "Changed settings take effect a moment after your last edit (short reconnect). Off: use Apply.",
                        s.autoApply, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(autoApply = v) } }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Packet size")
            MqCard(padding = PaddingValuesRows) {
                Column {
                    Column(Modifier.padding(vertical = 11.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Largest packet (MTU)", color = c.text, fontSize = 14.sp)
                        for ((mtu, label, dim) in MTU_OPTIONS) {
                            SplitRadio(s.pathMtu == mtu, editable, label, dim, c) {
                                settingsVm.update { it.copy(pathMtu = mtu) }
                            }
                        }
                    }
                    Hairline()
                    ToggleRow(
                        "Adjust packet size automatically",
                        "For networks that drop large packets. The server must have PMTUD on too.",
                        s.pmtud, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(pmtud = v) } }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Disclosure("Experiments", expOpen) { expOpen = !expOpen }
            if (expOpen) MqCard(padding = PaddingValuesRows) {
                Column {
                    ToggleRow(
                        "BBR3 speed control",
                        "Finds a changing Wi-Fi speed faster than BBR2 and keeps it despite packet loss; fills the line a little more. Not with Redundant. Downloads need server 1.7.3 or newer",
                        s.bbr3, editable, last = false,
                    ) { v -> settingsVm.update { it.copy(bbr3 = v) } }
                    ToggleRow(
                        "Native engine loop",
                        "Run the whole engine loop in C with microsecond timers — no JNI call per round",
                        s.nativeEngineLoop, editable, last = false,
                    ) { v -> settingsVm.update { it.copy(nativeEngineLoop = v) } }
                    ToggleRow(
                        "High-priority engine",
                        "The engine thread runs at audio priority: faster wake-ups, steadier latency; may cost some battery",
                        s.engineHighPriority, editable, last = true,
                    ) { v -> settingsVm.update { it.copy(engineHighPriority = v) } }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Disclosure("Event log (${events.size})", logOpen) { logOpen = !logOpen }
            if (logOpen) MqCard(padding = PaddingValuesRows) {
                Column {
                    if (events.isEmpty()) Text("No events.", color = c.t2, fontSize = 13.sp, modifier = Modifier.padding(vertical = 11.dp))
                    events.forEachIndexed { i, e ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(clock(e.time), color = c.t2, fontSize = 12.sp)
                            Box(Modifier.size(7.dp).clip(CircleShape).background(levelDot(e.kind, c)))
                            Text(eventText(e.kind), color = c.text, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
                        }
                        if (i != events.lastIndex) Hairline()
                    }
                }
            }
        }
    }
}

/** Smaller packets get through mobile networks with a lower MTU (464XLAT/CLAT, tunnels) at a little overhead. */
private val MTU_OPTIONS = listOf(
    Triple(0, "Automatic", "Full-size packets (default)"),
    Triple(1400, "1400", "If some networks connect but nothing loads"),
    Triple(1340, "1340", "For Wi-Fi that drops large packets, e.g. on trains; no IPv6 in the tunnel"),
    Triple(1280, "1280", "Smallest, if 1340 does not help; no IPv6, some apps fall back from QUIC to TCP"),
)

@Composable
internal fun Disclosure(label: String, open: Boolean, onToggle: () -> Unit) {
    Row(Modifier.clickable(role = Role.Button, onClick = onToggle).heightIn(min = 48.dp).wrapContentHeight(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel(label)
        Text(if (open) "▼" else "▶", color = LocalMqColors.current.t2, fontSize = 11.sp)
    }
}

/** Port number; can be cleared while typing (the last valid number then stays in effect). */
@Composable
internal fun PortField(label: String, port: Int, enabled: Boolean, hint: String? = null, onChange: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf(port.toString()) }
    LaunchedEffect(port) { if (text.toIntOrNull() != port && text.isNotEmpty()) text = port.toString() }
    val bad = (text.toIntOrNull() ?: 0) !in 1024..65535
    OutlinedTextField(
        value = text,
        onValueChange = { t ->
            text = t.filter { it in '0'..'9' }.take(5)
            text.toIntOrNull()?.let(onChange)
        },
        label = { Text(label) },
        isError = bad,
        supportingText = if (bad) ({ Text("1024–65535") }) else hint?.let { h -> { Text(h) } },
        singleLine = true, enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

private fun levelDot(kind: LogEvent.Kind, c: MqColors): Color = when (kind) {
    is LogEvent.Kind.Error -> c.red
    is LogEvent.Kind.Reconnecting, is LogEvent.Kind.PathRemoved -> c.orange
    else -> c.t2
}

/**
 * Auto-accept for Wi-Fi login pages (WifiLoginPrefs, not part of the tunnel config,
 * so changing it never reconnects) and the portals approved so far.
 */
@Composable
private fun WifiAutoAcceptRows(editable: Boolean) {
    val c = LocalMqColors.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var auto by remember { mutableStateOf(com.mqvpn.app.service.WifiLoginPrefs.autoAccept(ctx)) }
    var hosts by remember { mutableStateOf(com.mqvpn.app.service.WifiLoginPrefs.hosts(ctx).sorted()) }
    ToggleRow(
        "Accept Wi-Fi terms automatically",
        "For pages that only want a click (trains, supermarkets, many hotels): mqvpn accepts the terms for you. A new page is asked about once. Pages that want a name, room number or code stay yours",
        auto, editable, last = false,
    ) { v ->
        auto = v
        com.mqvpn.app.service.WifiLoginPrefs.setAutoAccept(ctx, v)
    }
    var learned by remember { mutableStateOf(com.mqvpn.app.service.PortalRecipes.all(ctx)) }
    var showLog by remember { mutableStateOf(false) }
    var noWifi by remember { mutableStateOf(false) }
    if (auto) {
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Text("Accepted automatically on", color = c.t2, fontSize = 13.sp)
            if (hosts.isEmpty() && learned.isEmpty()) Text("No portals yet", color = c.t2, fontSize = 13.sp)
            for ((site, steps) in learned.toSortedMap()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(site, color = c.text, fontSize = 14.sp)
                        Text(
                            "learned: " + steps.joinToString(", ") { it.describe() },
                            color = c.t2, fontSize = 12.sp, lineHeight = 17.sp,
                        )
                    }
                    TextButton({
                        com.mqvpn.app.service.PortalRecipes.remove(ctx, site)
                        learned = com.mqvpn.app.service.PortalRecipes.all(ctx)
                    }, enabled = editable) { Text("Remove", color = c.accent, fontSize = 13.sp) }
                }
            }
            for (h in hosts.filter { it !in learned.keys }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(h, color = c.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    TextButton({
                        com.mqvpn.app.service.WifiLoginPrefs.setHosts(ctx, hosts.toSet() - h)
                        hosts = com.mqvpn.app.service.WifiLoginPrefs.hosts(ctx).sorted()
                    }, enabled = editable) { Text("Remove", color = c.accent, fontSize = 13.sp) }
                }
            }
        }
    }
    Hairline()
    Row(
        Modifier.fillMaxWidth().clickable {
            noWifi = !com.mqvpn.app.service.WifiLoginWatcher.openLoginPage(ctx)
        }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Open Wi-Fi login page", color = c.text, fontSize = 14.sp)
            Text(
                if (noWifi) "No Wi-Fi connected"
                else "Over the Wi-Fi, around the VPN. mqvpn remembers your clicks and can do them by itself next time",
                color = c.t2, fontSize = 13.sp, lineHeight = 18.sp,
            )
        }
        Text("›", color = c.t2, fontSize = 18.sp)
    }
    Hairline()
    Row(
        Modifier.fillMaxWidth().clickable { showLog = true }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Wi-Fi login log", color = c.text, fontSize = 14.sp)
            Text("What mqvpn saw and did on login pages – copy it when one fails", color = c.t2, fontSize = 13.sp)
        }
        Text("›", color = c.t2, fontSize = 18.sp)
    }
    if (showLog) {
        val clip = androidx.compose.ui.platform.LocalClipboardManager.current
        var text by remember { mutableStateOf(com.mqvpn.app.service.PortalLog.read(ctx).ifBlank { "Nothing yet." }) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showLog = false },
            title = { Text("Wi-Fi login log") },
            text = {
                Text(
                    text,
                    fontSize = 12.sp, lineHeight = 16.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton({ clip.setText(androidx.compose.ui.text.AnnotatedString(text)) }) { Text("Copy") }
            },
            dismissButton = {
                Row {
                    TextButton({
                        com.mqvpn.app.service.PortalLog.clear(ctx)
                        text = "Nothing yet."
                    }) { Text("Clear") }
                    TextButton({ showLog = false }) { Text("Close") }
                }
            },
        )
    }
}
