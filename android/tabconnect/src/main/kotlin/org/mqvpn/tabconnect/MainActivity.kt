// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Box
import android.Manifest
import android.app.Activity
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Speeds survive a rotation. */
class StatsModel : ViewModel() {
    val rates = Rates()
}

class MainActivity : ComponentActivity() {
    private val model: StatsModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // colours of the phone app (its Theme.kt)
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(
                    primary = Color(0xFF0A84FF), onPrimary = Color.White, background = Color(0xFF1E1E20),
                    onBackground = Color(0xFFF5F5F7), surface = Color(0xFF2B2B2E), onSurface = Color(0xFFF5F5F7),
                    onSurfaceVariant = Color(0xFFA5A5AA),
                )
            } else {
                lightColorScheme(
                    primary = Color(0xFF0071E3), onPrimary = Color.White, background = Color(0xFFF5F5F7),
                    onBackground = Color(0xFF1D1D1F), surface = Color.White, onSurface = Color(0xFF1D1D1F),
                    onSurfaceVariant = Color(0xFF6A6A6F),
                )
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = colors.background) { App(model.rates) }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (Store(this).auto) ConnectService.send(this, ConnectService.OPENED)
    }
}

@Composable
private fun App(rates: Rates) {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    var setup by remember { mutableStateOf(store.config == null) }
    var auto by remember { mutableStateOf(store.auto) }
    var afterConsent by remember { mutableStateOf("") }

    /** SYNC = switch "Connect automatically" on, CONNECT = connect once. */
    fun go(action: String) {
        if (action == ConnectService.SYNC) {
            store.auto = true
            auto = true
        }
        ConnectService.send(ctx, action)
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) go(afterConsent)
    }

    fun askVpn() {
        val ask = VpnService.prepare(ctx)
        if (ask != null) consent.launch(ask) else go(afterConsent)
    }

    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        askVpn() // the service runs with or without notifications
    }

    /** Runs [action] once Android's notification and VPN questions are answered. */
    fun allowed(action: String) {
        afterConsent = action
        if (Build.VERSION.SDK_INT >= 33) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS) // no dialog if already answered
        } else {
            askVpn()
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val link by ConnectService.link.collectAsStateWithLifecycle()
        // a tablet held sideways: status left, statistics right
        val wide = !setup && link.linked && LocalConfiguration.current.screenWidthDp >= 840
        Column(Modifier.widthIn(max = if (wide) 1200.dp else 640.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("mqvpn Connect", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            if (setup) {
                SetupCard(
                    onCancel = if (store.config != null) ({ setup = false }) else null,
                    onSave = {
                        val first = store.config == null
                        store.config = it
                        setup = false
                        if (first) allowed(ConnectService.SYNC) else ConnectService.send(ctx, ConnectService.NEW_CONFIG)
                    },
                )
            } else {
                val status = @Composable {
                    StatusCard(
                        auto = auto,
                        onAuto = { on ->
                            if (on) {
                                allowed(ConnectService.SYNC)
                            } else {
                                store.auto = false
                                auto = false
                                ConnectService.send(ctx, ConnectService.SYNC)
                            }
                        },
                        onConnect = { allowed(ConnectService.CONNECT) },
                        onDisconnect = { ConnectService.send(ctx, ConnectService.DISCONNECT) },
                    )
                }
                val again = @Composable { TextButton({ setup = true }) { Text("Set up again") } }
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(2f), verticalArrangement = Arrangement.spacedBy(12.dp)) { status(); again() }
                        Column(Modifier.weight(3f), verticalArrangement = Arrangement.spacedBy(12.dp)) { StatsCard(rates) }
                    }
                } else {
                    status()
                    StatsCard(rates)
                    again()
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)

@Composable
private fun SetupCard(onCancel: (() -> Unit)?, onSave: (String) -> Unit) {
    // plain remember: the text has a private key, keep it out of the saved instance state
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun save(t: String) {
        try {
            PhoneConfig.parse(t)
            onSave(t)
        } catch (e: IllegalArgumentException) {
            error = e.message
        }
    }

    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let(::save) }
    Card {
        Hint(
            "On the phone, open mqvpn: Settings, Hotspot devices, WireGuard for hotspot devices. " +
                "Add this tablet there and scan its code, or paste the text shown below the code.",
        )
        Button({
            scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setPrompt(""))
        }) { Text("Scan QR code") }
        OutlinedTextField(
            text, { text = it }, Modifier.fillMaxWidth(), label = { Text("Config text") }, minLines = 4, maxLines = 12,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ save(text) }, enabled = text.isNotBlank()) { Text("Use text") }
            if (onCancel != null) TextButton(onCancel) { Text("Cancel") }
        }
    }
}

@Composable
private fun StatusCard(auto: Boolean, onAuto: (Boolean) -> Unit, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    val s by ConnectService.link.collectAsStateWithLifecycle()
    Card {
        Row(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(phaseColor(s.phase)))
            Text(title(s.phase), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Hint(detail(s))
        Row(
            Modifier.fillMaxWidth().toggleable(auto, role = Role.Switch, onValueChange = onAuto).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Connect automatically", Modifier.weight(1f), fontSize = 16.sp)
            Switch(auto, null)
        }
        when (s.phase) {
            Phase.CONNECTED, Phase.SILENT -> OutlinedButton(onDisconnect) { Text("Disconnect") }
            Phase.SEARCHING -> OutlinedButton(onDisconnect) { Text("Stop") }
            else -> Button(onConnect) { Text("Connect") }
        }
    }
}

private val LinkState.linked get() = phase == Phase.CONNECTED || phase == Phase.SILENT

@Composable
private fun phaseColor(p: Phase) = when (p) {
    Phase.CONNECTED -> Color(0xFF34C759)
    Phase.SILENT, Phase.STOPPED, Phase.NO_CONSENT -> ORANGE
    Phase.SEARCHING, Phase.WAITING -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private val ORANGE = Color(0xFFFF9800)

/** Same colours as in the phone app: Wi-Fi blue, mobile data orange. */
@Composable
private fun kindColor(kind: String) = when (kind) {
    "wifi" -> MaterialTheme.colorScheme.primary
    "cellular" -> ORANGE
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private class Shown(
    val chart: List<Rate>, val now: Long, val rx: Long, val tx: Long, val peakDown: Long, val peakUp: Long,
    val handshakeMs: Long,
)

/** Samples once a second, only while this is on screen and connected. */
@Composable
private fun StatsCard(rates: Rates) {
    val s by ConnectService.link.collectAsStateWithLifecycle()
    val linked = s.linked
    val vpn = Vpn.get(LocalContext.current)
    val owner = LocalLifecycleOwner.current
    var shown by remember { mutableStateOf<Shown?>(null) }
    var ping by remember { mutableStateOf<Double?>(null) }
    var lines by remember { mutableStateOf<PhoneView?>(null) }

    LaunchedEffect(linked, s.session) {
        shown = null
        ping = null
        lines = null
        if (linked) owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                while (true) {
                    ping = vpn.ping(1000)
                    delay(3000)
                }
            }
            launch {
                val calc = PhoneLines()
                var missed = 0
                while (true) {
                    val answer = vpn.phoneLines()
                    missed = if (answer == null) missed + 1 else 0
                    // one lost answer is no reason to blink
                    if (answer != null) {
                        lines = PhoneView(calc.add(answer.lines, SystemClock.elapsedRealtime()), answer.session)
                    } else if (missed > 2) {
                        lines = null
                    }
                    delay(if (lines != null) PhoneLines.POLL_MS else PhoneLines.RETRY_MS)
                }
            }
            while (true) {
                vpn.stats()?.let {
                    val now = SystemClock.elapsedRealtime()
                    rates.add(s.session, it.rx, it.tx, now)
                    shown = Shown(rates.samples.toList(), now, it.rx, it.tx, rates.peakDown, rates.peakUp, it.handshakeMs)
                }
                delay(1000)
            }
        }
    }

    val x = shown ?: return
    val down = MaterialTheme.colorScheme.primary
    val up = if (isSystemInDarkTheme()) Color(0xFF30D158) else Color(0xFF1E7B34)
    Card {
        val last = x.chart.lastOrNull()
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Text("↓ ${formatBps(last?.down ?: 0)}", color = down, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text("↑ ${formatBps(last?.up ?: 0)}", color = up, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        val top = ceilNice(x.chart.maxOfOrNull { maxOf(it.down, it.up) } ?: 0)
        Hint("Last 60 s, top line ${formatBps(top)}")
        val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
        Canvas(Modifier.fillMaxWidth().height(120.dp)) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx()))
            for (i in 0..2) {
                val y = size.height * i / 2
                drawLine(grid, Offset(0f, y), Offset(size.width, y), pathEffect = if (i == 2) null else dash)
            }
            fun at(r: Rate, bps: Long) = Offset(
                size.width * (1 - (x.now - r.atMs).toFloat() / Rates.WINDOW_MS),
                size.height * (1 - bps.toFloat() / top),
            )
            x.chart.zipWithNext { a, b ->
                if (b.atMs - a.atMs <= Rates.GAP_MS) {
                    drawLine(up, at(a, a.up), at(b, b.up), 2.dp.toPx())
                    drawLine(down, at(a, a.down), at(b, b.down), 2.dp.toPx())
                }
            }
        }
        Line("This connection", "↓ ${formatBytes(x.rx)}   ↑ ${formatBytes(x.tx)}")
        Line("Peak (while shown)", "↓ ${formatBps(x.peakDown)}   ↑ ${formatBps(x.peakUp)}")
        Line("Ping to the phone", ping?.let { "%.0f ms".format(it) } ?: "no answer")
        val age = (System.currentTimeMillis() - x.handshakeMs).coerceAtLeast(0) / 1000
        Line("Last handshake", if (x.handshakeMs > 0) formatAge(age) else "none yet")
    }
    lines?.let { l ->
        Card {
            Text("The phone's connections", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Hint("All traffic of the phone's tunnel, its own included")
            for (r in l.now) Dotted(r.line.id.substringBefore('-'), r.line.name, PhoneLines.describe(r))
            val all = l.session.sumOf { it.rx + it.tx }
            if (all > 0) {
                Text("Since the phone connected", fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))) {
                    for (t in l.session) {
                        val w = (t.rx + t.tx).toFloat() / all
                        if (w > 0) Box(Modifier.weight(w).fillMaxHeight().background(kindColor(t.kind)))
                    }
                }
                for (t in l.session) Dotted(t.kind, t.name, PhoneLines.describe(t, l.session))
            }
        }
    }
}

@Composable
private fun Dotted(kind: String, label: String, value: String) = Row(
    Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(kindColor(kind)))
    Column {
        Text(label, fontSize = 15.sp)
        Hint(value)
    }
}

@Composable
private fun Line(label: String, value: String) = Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
    Text(value, fontSize = 15.sp, textAlign = TextAlign.End)
}
