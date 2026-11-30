// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.service

import com.mqvpn.app.history.LinkKind
import com.mqvpn.app.history.linkKindOf
import com.mqvpn.sdk.core.model.PathInfo
import java.util.Locale
import kotlin.math.roundToInt

/** Rates over the last sample window, in bit/s. */
data class LiveRates(
    val downBps: Long,
    val upBps: Long,
    val wifiBps: Long,
    val cellularBps: Long,
    val otherBps: Long,
) {
    val linkBps: Long get() = wifiBps + cellularBps + otherBps
}

/** Bytes since the meter started; a path that goes away keeps its share. */
data class LiveTotals(
    val rx: Long = 0,
    val tx: Long = 0,
    val wifi: Long = 0,
    val cellular: Long = 0,
    val other: Long = 0,
)

/**
 * Turns the cumulative per-path counters into rates. The path counters are
 * used, not the tunnel's VpnStats: those count only DATAGRAM traffic, so a
 * download over the TCP boost lane would read as 0. A counter that goes
 * backwards and a path seen for the first time count as 0 for that window.
 */
class RateMeter {
    private var lastNs = -1L
    private val lastPath = HashMap<Long, LongArray>() // handle -> [rx, tx]

    /** Running totals; a path's counters start at 0 when it is added, so its first reading counts whole. */
    var totals = LiveTotals()
        private set

    /** Null for the first sample (no window yet) or a window under 100 ms. */
    fun sample(nowNs: Long, paths: List<PathInfo>): LiveRates? {
        val dtNs = nowNs - lastNs
        val first = lastNs < 0
        if (!first && dtNs < 100_000_000L) return null

        var down = 0L
        var up = 0L
        var wifi = 0L
        var cell = 0L
        var other = 0L
        var t = totals
        val seen = HashMap<Long, LongArray>(paths.size)
        for (p in paths) {
            seen[p.handle] = longArrayOf(p.bytesRx, p.bytesTx)
            val prev = lastPath[p.handle]
            val dRx = (p.bytesRx - (prev?.get(0) ?: 0)).coerceAtLeast(0)
            val dTx = (p.bytesTx - (prev?.get(1) ?: 0)).coerceAtLeast(0)
            val kind = linkKindOf(p.iface)
            t = t.copy(
                rx = t.rx + dRx,
                tx = t.tx + dTx,
                wifi = t.wifi + if (kind == LinkKind.WIFI) dRx + dTx else 0,
                cellular = t.cellular + if (kind == LinkKind.CELLULAR) dRx + dTx else 0,
                other = t.other + if (kind == LinkKind.OTHER) dRx + dTx else 0,
            )
            if (prev == null) continue // no window for a path seen first: no rate spike
            down += dRx
            up += dTx
            when (kind) {
                LinkKind.WIFI -> wifi += dRx + dTx
                LinkKind.CELLULAR -> cell += dRx + dTx
                LinkKind.OTHER -> other += dRx + dTx
            }
        }
        totals = t

        lastNs = nowNs
        lastPath.clear()
        lastPath.putAll(seen)
        if (first) return null

        fun bps(bytes: Long) = bytes * 8 * 1_000_000_000L / dtNs
        return LiveRates(bps(down), bps(up), bps(wifi), bps(cell), bps(other))
    }
}

/** Text of the connected notification: one collapsed line and the expanded lines. */
data class NotificationText(val short: String, val expanded: String)

fun notificationText(rates: LiveRates?, totals: LiveTotals): NotificationText {
    val rateLine = if (rates == null) {
        "↓ – · ↑ –"
    } else {
        "↓ ${fmtRate(rates.downBps)} · ↑ ${fmtRate(rates.upBps)}"
    }

    val nowSplit = rates?.takeIf { it.linkBps > MIN_SPLIT_BPS }?.let {
        splitText(it.wifiBps, it.cellularBps, it.otherBps)
    }
    val linkTotal = totals.wifi + totals.cellular + totals.other
    val sessionSplit = if (linkTotal > 0) splitText(totals.wifi, totals.cellular, totals.other) else null

    val short = listOfNotNull(rateLine, nowSplit).joinToString(" · ")
    val expanded = listOfNotNull(
        rateLine,
        "Now: " + (nowSplit ?: "idle"),
        "Session: ↓ ${fmtSize(totals.rx)} · ↑ ${fmtSize(totals.tx)}" +
            (sessionSplit?.let { " · $it" } ?: ""),
    ).joinToString("\n")
    return NotificationText(short, expanded)
}

/** "Wi-Fi 72 % · Cellular 28 %"; kinds with no share are left out. */
private fun splitText(wifi: Long, cell: Long, other: Long): String {
    val t = (wifi + cell + other).toDouble()
    return listOf("Wi-Fi" to wifi, "Cellular" to cell, "Other" to other)
        .filter { it.second > 0 }
        .joinToString(" · ") { (name, v) -> "$name ${(v / t * 100).roundToInt()} %" }
}

internal fun fmtRate(bps: Long): String = when {
    bps >= 1_000_000 -> {
        val v = bps / 1_000_000.0
        String.format(Locale.US, if (v >= 100) "%.0f Mbit/s" else "%.1f Mbit/s", v)
    }
    else -> String.format(Locale.US, "%.0f kbit/s", bps / 1000.0)
}

internal fun fmtSize(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return when {
        mb < 1 -> String.format(Locale.US, "%.0f kB", bytes / 1000.0)
        mb < 1000 -> String.format(Locale.US, "%.0f MB", mb)
        else -> String.format(Locale.US, "%.2f GB", mb / 1000)
    }
}

/** Below this the split of a window is noise (keepalives, ACKs). */
private const val MIN_SPLIT_BPS = 50_000L
