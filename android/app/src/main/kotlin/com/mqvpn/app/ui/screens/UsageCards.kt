// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mqvpn.app.history.LinkKind
import com.mqvpn.app.history.LinkSplit
import com.mqvpn.app.history.SessionRecord
import com.mqvpn.app.history.UsageSummary
import com.mqvpn.app.ui.fmtElapsed
import com.mqvpn.app.ui.fmtMbps
import com.mqvpn.app.ui.theme.LocalMqColors
import com.mqvpn.app.ui.theme.MqColors
import java.util.Calendar
import kotlin.math.roundToInt

internal fun kindColor(kind: LinkKind, c: MqColors): Color = when (kind) {
    LinkKind.WIFI -> c.accent
    LinkKind.CELLULAR -> c.orange
    LinkKind.OTHER -> c.t2
}

internal fun kindName(kind: LinkKind) = when (kind) {
    LinkKind.WIFI -> "Wi-Fi"
    LinkKind.CELLULAR -> "Cellular"
    LinkKind.OTHER -> "Other"
}

/** [kindColor] dark enough for text. */
private fun kindText(kind: LinkKind, c: MqColors) = if (kind == LinkKind.CELLULAR) c.warnText else kindColor(kind, c)

private fun pct(share: Double) = "${(share * 100).roundToInt()} %"

/** Horizontal bar, one segment per link kind sized by its share of the bytes. */
@Composable
internal fun LinkSplitBar(split: LinkSplit, c: MqColors, height: Dp = 8.dp) {
    Row(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height / 2)).background(c.fill)) {
        if (split.total > 0) {
            LinkKind.entries.forEach { k ->
                val w = split.share(k).toFloat()
                if (w > 0f) Box(Modifier.weight(w).fillMaxHeight().background(kindColor(k, c)))
            }
        }
    }
}

/** "Wi-Fi 72 % · Cellular 28 %" with colored names; kinds with no bytes are left out. */
@Composable
internal fun LinkSplitLegend(split: LinkSplit, c: MqColors, withBytes: Boolean = false) {
    if (split.total <= 0) {
        Text("No data yet", color = c.t2, fontSize = 13.sp)
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LinkKind.entries.forEach { k ->
            val b = when (k) {
                LinkKind.WIFI -> split.wifi
                LinkKind.CELLULAR -> split.cellular
                LinkKind.OTHER -> split.other
            }
            if (b > 0) {
                Text(
                    "${kindName(k)} ${pct(split.share(k))}" + if (withBytes) " (${fmtBytes(b)})" else "",
                    color = kindText(k, c), fontSize = 13.sp, fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/** Live: how the running connection's bytes are spread over Wi-Fi and cellular. */
@Composable
fun LiveSplitCard(split: LinkSplit) {
    val c = LocalMqColors.current
    MqCard(padding = PaddingValuesRows) {
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Connection split (this session)", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            LinkSplitBar(split, c)
            LinkSplitLegend(split, c, withBytes = true)
        }
    }
}

private val RANGES = listOf("Today", "7 days", "30 days")

private fun rangeStart(index: Int, nowMs: Long): Long {
    val cal = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    if (index == 1) cal.add(Calendar.DAY_OF_YEAR, -6)
    if (index == 2) cal.add(Calendar.DAY_OF_YEAR, -29)
    return cal.timeInMillis
}

/** Totals of finished sessions for today / the last 7 / 30 days. */
@Composable
fun UsageSummaryCard(records: List<SessionRecord>) {
    if (records.isEmpty()) return
    val c = LocalMqColors.current
    var range by rememberSaveable { mutableIntStateOf(1) }
    val u = remember(records, range) { UsageSummary.of(records, rangeStart(range, System.currentTimeMillis())) }

    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("Usage", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        RANGES.forEachIndexed { i, label ->
            Text(
                label, fontSize = 13.sp,
                color = if (i == range) c.text else c.t2,
                fontWeight = if (i == range) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .background(if (i == range) c.fill else Color.Transparent)
                    .selectable(i == range, role = Role.RadioButton) { range = i }
                    .heightIn(min = 44.dp).wrapContentHeight().padding(horizontal = 8.dp),
            )
        }
    }
    MqCard(padding = PaddingValuesRows) {
        Column {
            if (u.sessions == 0) {
                Text("No finished sessions in this period.", color = c.t2, fontSize = 14.sp,
                    modifier = Modifier.padding(vertical = 10.dp))
                return@Column
            }
            Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinkSplitBar(u.split, c)
                LinkSplitLegend(u.split, c)
            }
            KvRow("Sessions", "${u.sessions} · ${fmtElapsed(u.connectedMs / 1000)}", c, false)
            KvRow("Data", "↓ ${fmtBytes(u.bytesRx)} · ↑ ${fmtBytes(u.bytesTx)}", c, false)
            KvRow("Cellular data", fmtBytes(u.split.cellular), c, false)
            KvRow("Average / peak ↓", "${fmtMbps(u.avgDlBps)} / ${fmtMbps(u.peakDlBps)} Mbps", c, true)
        }
    }
}
