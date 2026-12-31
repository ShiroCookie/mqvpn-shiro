// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import kotlinx.coroutines.delay
import java.util.Date
import java.text.DateFormat
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.app.ui.theme.MqColors
import com.mqvpn.app.ui.pathStatusName
import com.mqvpn.app.ui.ifaceDisplayName
import com.mqvpn.app.ui.fmtMbps
import com.mqvpn.app.history.linkSplit
import com.mqvpn.app.history.Interruption
import com.mqvpn.app.history.MeasurementRecorder
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Row
import com.mqvpn.app.ui.components.LinkText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mqvpn.app.ui.BufferWaitCard
import com.mqvpn.app.ui.Direction
import com.mqvpn.app.ui.MqvpnViewModel
import com.mqvpn.app.ui.RateChartCard
import com.mqvpn.app.ui.ReorderRateCard
import com.mqvpn.app.history.ServerRates
import com.mqvpn.app.history.liveLinkSplit
import com.mqvpn.app.ui.SessionHistoryViewModel
import com.mqvpn.app.ui.SettingsViewModel
import com.mqvpn.app.ui.fmtElapsed
import com.mqvpn.app.ui.theme.LocalMqColors
import com.mqvpn.sdk.core.model.MqvpnState
import java.util.Locale

// Copy: mqvpn-desktop/src/screens/Stats.svelte; reorder panel rows per the approved Android mock.
@Composable
fun StatsScreen(
    vm: MqvpnViewModel,
    settingsVm: SettingsViewModel,
    onGoHome: () -> Unit,
    modifier: Modifier = Modifier,
    historyVm: SessionHistoryViewModel = hiltViewModel(),
) {
    val c = LocalMqColors.current
    val state by vm.vpnState.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val history by vm.bandwidthHistory.collectAsStateWithLifecycle()
    val reorder by vm.reorderHistory.collectAsStateWithLifecycle()
    val loss by vm.lossPct.collectAsStateWithLifecycle()
    val elapsed by vm.elapsedSec.collectAsStateWithLifecycle()
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val sessions by historyVm.history.collectAsStateWithLifecycle()
    val livePaths by vm.paths.collectAsStateWithLifecycle()
    val negotiated by vm.negotiated.collectAsStateWithLifecycle()
    val lines by vm.lineDetails.collectAsStateWithLifecycle()
    val live by historyVm.live.collectAsStateWithLifecycle()
    var details by rememberSaveable { mutableStateOf(false) }
    val outages = remember(live) { live?.interruptions.orEmpty().filter { it.line == null } }
    val outage = outages.firstOrNull { it.endMs == null }
    // Charts take the wall clock; a new sample (1 Hz) is what triggers recomposition. During an
    // outage no samples come: then the clock itself ticks.
    var clock by remember { mutableLongStateOf(0L) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(outage == null, owner) {
        if (outage != null) owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { clock = System.currentTimeMillis(); delay(1_000) }
        }
    }
    val nowMs = remember(history, reorder, live, clock) { System.currentTimeMillis() }

    Column(
        modifier.fillMaxSize().background(c.win).verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Statistics", color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        // The recorder keeps the session through an outage, so the page stays too.
        if (live != null || state is MqvpnState.Connected || state is MqvpnState.Reconnecting) {
            if (outage != null) {
                Text(
                    "Connection lost for ${fmtGap(nowMs - outage.startMs)}. Reconnecting…",
                    color = c.warnText, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                )
            }
            RateChartCard("Download", history, Direction.DOWNLOAD, nowMs, outages = outages)
            RateChartCard("Upload", history, Direction.UPLOAD, nowMs, outages = outages)
            val r = live?.record
            LiveSplitCard(r?.linkSplit() ?: liveLinkSplit(livePaths))
            MqCard(padding = PaddingValuesRows) {
                Column {
                    val drops = r?.reconnects ?: 0
                    KvRow("Session time", r?.let { fmtElapsed((nowMs - it.startMs).coerceAtLeast(0) / 1000) } ?: "—", c, false)
                    if (drops > 0) KvRow("Since the last reconnect", elapsed?.let(::fmtElapsed) ?: "—", c, false)
                    // the whole session, lines that are gone included (stats alone would miss TCP boost)
                    KvRow("Data received", fmtBytes(r?.bytesRx ?: stats.bytesRx), c, false)
                    KvRow("Data sent", fmtBytes(r?.bytesTx ?: stats.bytesTx), c, false)
                    KvRow("Latency", "${stats.srttMs} ms" + (r?.avgSrttMs?.let { " (average $it ms)" } ?: ""), c, false)
                    // fractions (0.02 = 2%)
                    KvRow("Packet loss", (loss?.let(::fmtLoss) ?: "—") + (r?.lossFraction?.let { " (session ${fmtLoss(it)})" } ?: ""), c, false)
                    KvRow("Reconnects", drops.toString(), c, true)
                }
            }
            InterruptionsCard(live?.interruptions.orEmpty(), nowMs, c)
            MeasurementCard(historyVm.measurement, c)
            Disclosure("Technical details", details) { details = !details }
            if (details) {
                livePaths.filter { it.status != PATH_CLOSED }.forEach { p -> LineDetailCard(p, lines.firstOrNull { it.detail.handle == p.handle }, c) }
                ServerCard(vm, livePaths, c)
                MqCard(padding = PaddingValuesRows) {
                    Column {
                        // What the server actually took, not just what is set (upstream #595)
                        val boost = negotiated.hybrid == com.mqvpn.sdk.core.model.Negotiation.ON
                        KvRow("TCP boost", negText(negotiated.hybrid), c, false)
                        if (boost) {
                            KvRow("TCP connections", "${stats.tcpFlowsActive} open, ${stats.tcpFlowsTotal} in all", c, false)
                            KvRow("Packets sent by TCP boost", "%,d".format(stats.lanePktsTcp), c, false)
                        }
                        KvRow("Datagrams sent / received", "%,d / %,d".format(stats.dgramSent, stats.dgramRecv), c, false)
                        KvRow("Datagrams lost", "%,d".format(stats.dgramLost), c, false)
                        (state as? MqvpnState.Connected)?.let { KvRow("Tunnel MTU", "${it.tunnelInfo.mtu}", c, false) }
                        r?.let { KvRow("Peak", "↓ ${fmtMbps(it.peakDlBps)} · ↑ ${fmtMbps(it.peakUlBps)} Mbps", c, false) }
                        KvRow("Reorder", negText(negotiated.reorder), c, true)
                    }
                }
                if (draft?.reorderEnabled == true) {
                    ReorderRateCard(reorder, nowMs)
                    BufferWaitCard(reorder, nowMs)
                    val q = reorder.cumulative
                    MqCard(padding = PaddingValuesRows) {
                        Column {
                            KvRow("Packets delivered", "%,d".format(q.delivered), c, false)
                            KvRow("Out-of-order gaps", "%,d".format(q.gapCount), c, false)
                            KvRow("Recovered in buffer", "%,d".format(q.gapFilled), c, false)
                            KvRow("Lost to timeout", "%,d".format(q.gapTimeout), c, true)
                        }
                    }
                }
            }
        } else {
            Column(
                Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Filled.BarChart, null, tint = c.t2, modifier = Modifier.padding(4.dp))
                Text("Connect to see live statistics", color = c.t2, fontSize = 14.sp)
                LinkText("Go to Home", onClick = onGoHome)
            }
        }
        if (live == null && state !is MqvpnState.Connected && state !is MqvpnState.Reconnecting) {
            // one that ended with the tunnel can still be passed on
            val m by historyVm.measurement.ui.collectAsStateWithLifecycle()
            if (m !is MeasurementRecorder.Ui.Idle) MeasurementCard(historyVm.measurement, c)
        }
        UsageSummaryCard(sessions)
        SessionHistorySection(sessions, historyVm::clear)
    }
}

/** desktop fmtMB: whole MB under 1000, else GB with two decimals. */
internal fun fmtBytes(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (mb < 1000) String.format(Locale.US, "%.0f MB", mb) else String.format(Locale.US, "%.2f GB", mb / 1000)
}

private fun negText(n: com.mqvpn.sdk.core.model.Negotiation?): String = when (n) {
    com.mqvpn.sdk.core.model.Negotiation.ON -> "Active"
    com.mqvpn.sdk.core.model.Negotiation.REFUSED -> "Refused by server"
    com.mqvpn.sdk.core.model.Negotiation.OFF -> "Off"
    null -> "—"
}

private const val PATH_CLOSED = 4
private const val SHOWN_INTERRUPTIONS = 5

private fun fmtLoss(f: Double) = String.format(Locale.US, "%.1f%%", f * 100)

/** "4 s", "2 min 5 s", "1:02:03". */
internal fun fmtGap(ms: Long): String {
    val s = ((ms + 500) / 1000).coerceAtLeast(1)
    return if (s < 60) "$s s" else if (s < 3600) "${s / 60} min ${s % 60} s" else fmtElapsed(s)
}

/** What went away in this session, when and for how long; the newest first. */
@Composable
private fun InterruptionsCard(all: List<Interruption>, nowMs: Long, c: MqColors) {
    if (all.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    MqCard(padding = PaddingValues14) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Interruptions", color = c.text, fontSize = 16.sp)
            (if (open) all else all.take(SHOWN_INTERRUPTIONS)).forEach { i ->
                val gap = fmtGap((i.endMs ?: nowMs) - i.startMs)
                Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                    Row {
                        Text(
                            i.line?.let { "$it away" } ?: "Tunnel lost",
                            color = if (i.line == null) c.errText else c.text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(time.format(Date(i.startMs)), color = c.t2, fontSize = 13.sp)
                    }
                    Text(
                        buildString {
                            append(if (i.endMs == null) "for $gap, still away" else "back after $gap")
                            if (i.line == null && i.before.isNotEmpty()) {
                                append(" · before: ${i.before.joinToString(" + ")}")
                                if (i.after.isNotEmpty() && i.after != i.before) append(", after: ${i.after.joinToString(" + ")}")
                            } else if (i.line != null && all.none { it.line == null && it.startMs == i.startMs }) append(" · the tunnel stayed up")
                        },
                        color = c.t2, fontSize = 13.sp,
                    )
                }
            }
            if (!open && all.size > SHOWN_INTERRUPTIONS) LinkText("Show all ${all.size}") { open = true }
        }
    }
}

@Composable
private fun LineDetailCard(p: PathInfo, d: MqvpnViewModel.LineDetail?, c: MqColors) {
    MqCard(padding = PaddingValuesRows) {
        Column {
            Row(Modifier.padding(vertical = 10.dp)) {
                Text(ifaceDisplayName(p.iface), color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(pathStatusName(p.status), color = c.t2, fontSize = 13.sp)
            }
            if (p.serverIp.isNotEmpty()) KvRow("Server address", p.serverIp, c, false)
            if (d != null) {
                val t = d.detail
                KvRow("Latency (lowest)", "${fmtMs(t.srttUs)} (${fmtMs(t.minRttUs)})", c, false)
                KvRow("Upload loss, last 30 s", d.loss?.let(::fmtLoss) ?: "—", c, false)
                KvRow("Packets lost / sent", "%,d / %,d".format(t.pktLost, t.pktSent), c, false)
                KvRow("Packets received", "%,d".format(t.pktRecv), c, false)
                // at most one window per round trip
                val cap = if (t.srttUs > 0) " (up to ${fmtMbps(t.cwnd * 8_000_000 / t.srttUs)} Mbps)" else ""
                KvRow("Send window", "${t.cwnd / 1024} KiB$cap", c, false)
                KvRow("On the way", "${t.inFlight / 1024} KiB", c, false)
            }
            KvRow("Data", "↓ ${fmtBytes(p.bytesRx)} · ↑ ${fmtBytes(p.bytesTx)}", c, true)
        }
    }
}

/** The server's side, asked for only while this is on screen. */
@Composable
private fun ServerCard(vm: MqvpnViewModel, paths: List<PathInfo>, c: MqColors) {
    val r by vm.serverRates.collectAsStateWithLifecycle(null)
    ServerCard(r, paths, c)
}

@Composable
internal fun ServerCard(r: ServerRates?, paths: List<PathInfo>, c: MqColors) {
    MqCard(padding = PaddingValuesRows) {
        Column {
            Text("Server", color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 10.dp))
            if (r == null) {
                Text(
                    "No figures from the server yet. It needs version 1.7.4 or later.",
                    color = c.t2, fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp),
                )
                return@Column
            }
            KvRow("Version", r.stats.version, c, false)
            KvRow("Speed control", r.stats.ccName, c, false)
            KvRow("Load", "${r.cpuPercent}% of one core", c, r.lines.isEmpty())
            r.lines.forEachIndexed { i, l ->
                val name = paths.firstOrNull { it.handle == l.line.handle }?.let { ifaceDisplayName(it.iface) } ?: "Other line"
                KvRow("Sends to $name", "${fmtMbps(l.bps)} Mbps", c, false)
                KvRow("Latency (lowest)", "${fmtMs(l.line.srttUs)} (${fmtMs(l.line.minRttUs)})", c, false)
                KvRow("Loss now", l.loss?.let(::fmtLoss) ?: "—", c, false)
                val cap = if (l.line.srttUs > 0) " (up to ${fmtMbps(l.line.cwnd * 8_000_000 / l.line.srttUs)} Mbps)" else ""
                KvRow("Send window", "${l.line.cwnd / 1024} KiB$cap", c, false)
                KvRow("On the way", "${l.line.inFlight / 1024} KiB", c, false)
                KvRow("Sent again on another line", fmtBytes(l.line.resentBytes), c, i == r.lines.lastIndex)
            }
        }
    }
}

private fun fmtMs(us: Long) = String.format(Locale.US, "%.1f ms", us / 1000.0)
