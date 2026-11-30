// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mqvpn.app.history.EndReason
import com.mqvpn.app.history.LinkKind
import com.mqvpn.app.history.LinkSplit
import com.mqvpn.app.history.activeMsOf
import com.mqvpn.app.history.downloadSplit
import com.mqvpn.app.history.linkSplit
import com.mqvpn.app.history.SessionRecord
import com.mqvpn.app.ui.fmtElapsed
import com.mqvpn.app.ui.fmtMbps
import com.mqvpn.app.ui.theme.LocalMqColors
import com.mqvpn.app.ui.theme.MqColors
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private const val COLLAPSED_LIMIT = 20

/** "Past sessions": one row per finished session, tap a row for its details. */
@Composable
fun SessionHistorySection(records: List<SessionRecord>, onClear: () -> Unit) {
    val c = LocalMqColors.current
    var expanded by rememberSaveable { mutableStateOf(setOf<Long>()) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text("Past sessions", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        if (records.isNotEmpty()) {
            Text("Clear", color = c.accent, fontSize = 13.sp, modifier = Modifier.clickable { confirmClear = true }.padding(4.dp))
        }
    }
    if (records.isEmpty()) {
        Text("Finished sessions appear here.", color = c.t2, fontSize = 13.sp)
        return
    }
    val shown = if (showAll) records else records.take(COLLAPSED_LIMIT)
    MqCard(padding = PaddingValuesRows) {
        Column {
            shown.forEachIndexed { i, r ->
                SessionRow(r, open = r.startMs in expanded, last = i == shown.lastIndex, c = c) {
                    expanded = if (r.startMs in expanded) expanded - r.startMs else expanded + r.startMs
                }
            }
        }
    }
    if (!showAll && records.size > COLLAPSED_LIMIT) {
        Text("Show all ${records.size}", color = c.accent, fontSize = 13.sp,
            modifier = Modifier.clickable { showAll = true }.padding(8.dp))
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear session history?") },
            text = { Text("All ${records.size} recorded sessions are deleted.") },
            confirmButton = { TextButton(onClick = { confirmClear = false; onClear() }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SessionRow(r: SessionRecord, open: Boolean, last: Boolean, c: MqColors, onToggle: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(fmtWhen(r.startMs), color = c.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(fmtElapsed(r.connectedMs / 1000), color = c.t2, fontSize = 12.5.sp)
        }
        Text(
            "↓ ${fmtBytes(r.bytesRx)} · ↑ ${fmtBytes(r.bytesTx)} · avg ↓ ${fmtMbps(r.avgDlBps)} Mbps" +
                if (r.endReason != EndReason.DISCONNECTED) " · ${endLabel(r)}" else "",
            color = if (r.endReason == EndReason.ERROR) c.red else c.t2, fontSize = 12.sp,
        )
        val split = r.linkSplit()
        if (split.total > 0) LinkSplitBar(split, c, height = 5.dp)
    }
    if (open) {
        Column(Modifier.padding(start = 8.dp, bottom = 6.dp)) {
            val split = r.linkSplit()
            if (split.total > 0) {
                Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinkSplitLegend(split, c)
                }
            }
            val down = r.downloadSplit()
            val up = r.linkSplit().let { all ->
                LinkSplit(all.wifi - down.wifi, all.cellular - down.cellular, all.other - down.other)
            }
            LinkKind.entries.forEach { k ->
                val d = down.bytesOf(k)
                val u = up.bytesOf(k)
                val active = r.activeMsOf(k)
                if (d > 0 || u > 0 || active > 0) {
                    KvRow(
                        kindName(k),
                        "↓ ${fmtBytes(d)} · ↑ ${fmtBytes(u)}" +
                            if (active > 0) " · up ${fmtElapsed(active / 1000)}" else "",
                        c, false,
                    )
                }
            }
            KvRow("Peak", "↓ ${fmtMbps(r.peakDlBps)} · ↑ ${fmtMbps(r.peakUlBps)} Mbps", c, false)
            KvRow("Average", "↓ ${fmtMbps(r.avgDlBps)} · ↑ ${fmtMbps(r.avgUlBps)} Mbps", c, false)
            KvRow("Latency", r.avgSrttMs?.let { "$it ms (min ${r.minSrttMs} ms)" } ?: "—", c, false)
            KvRow("Packet loss", r.lossFraction?.let { String.format(Locale.US, "%.1f%%", it * 100) } ?: "—", c, false)
            KvRow("Reconnects", r.reconnects.toString(), c, false)
            if (r.mode.isNotEmpty()) KvRow("Mode", r.mode, c, false)
            if (r.server.isNotEmpty()) KvRow("Server", r.server, c, false)
            KvRow("Ended", "${fmtTime(r.endMs)} · ${endLabel(r)}", c, true)
        }
    }
    if (!last && !open) Box(Modifier.fillMaxWidth().height(1.dp).background(c.sep))
}

private fun endLabel(r: SessionRecord) = when (r.endReason) {
    EndReason.DISCONNECTED -> "Disconnected"
    EndReason.ERROR -> "Error" + (r.errorText?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
    EndReason.INTERRUPTED -> "Interrupted (app was stopped)"
}

private fun fmtWhen(ms: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

private fun fmtTime(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))
