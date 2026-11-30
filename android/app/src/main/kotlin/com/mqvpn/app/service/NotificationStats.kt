// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.service

import com.mqvpn.app.history.LinkKind
import com.mqvpn.app.history.linkKindOf
import com.mqvpn.app.history.liveLinkSplit
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.VpnStats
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

/**
 * Turns the cumulative tunnel and path counters into rates. A counter that
 * goes backwards (reconnect, path re-added) counts as 0 for that window.
 */
class RateMeter {
    private var lastNs = -1L
    private var lastRx = 0L
    private var lastTx = 0L
    private val lastPath = HashMap<Long, Long>() // handle -> rx + tx

    /** Null for the first sample (no window yet) or a window under 100 ms. */
    fun sample(nowNs: Long, stats: VpnStats, paths: List<PathInfo>): LiveRates? {
        val dtNs = nowNs - lastNs
        val first = lastNs < 0
        if (!first && dtNs < 100_000_000L) return null

        var wifi = 0L
        var cell = 0L
        var other = 0L
        val seen = HashMap<Long, Long>(paths.size)
        for (p in paths) {
            val total = p.bytesRx + p.bytesTx
            seen[p.handle] = total
            val d = (total - (lastPath[p.handle] ?: total)).coerceAtLeast(0)
            when (linkKindOf(p.iface)) {
                LinkKind.WIFI -> wifi += d
                LinkKind.CELLULAR -> cell += d
                LinkKind.OTHER -> other += d
            }
        }
        val dRx = (stats.bytesRx - lastRx).coerceAtLeast(0)
        val dTx = (stats.bytesTx - lastTx).coerceAtLeast(0)

        lastNs = nowNs
        lastRx = stats.bytesRx
        lastTx = stats.bytesTx
        lastPath.clear()
        lastPath.putAll(seen)
        if (first) return null

        fun bps(bytes: Long) = bytes * 8 * 1_000_000_000L / dtNs
        return LiveRates(bps(dRx), bps(dTx), bps(wifi), bps(cell), bps(other))
    }

    fun reset() {
        lastNs = -1
        lastPath.clear()
    }
}

/** Text of the connected notification: one collapsed line and the expanded lines. */
data class NotificationText(val short: String, val expanded: String)

fun notificationText(rates: LiveRates?, stats: VpnStats, paths: List<PathInfo>): NotificationText {
    val rateLine = if (rates == null) {
        "↓ – · ↑ –"
    } else {
        "↓ ${fmtRate(rates.downBps)} · ↑ ${fmtRate(rates.upBps)}"
    }

    val nowSplit = rates?.takeIf { it.linkBps > MIN_SPLIT_BPS }?.let {
        splitText(it.wifiBps, it.cellularBps, it.otherBps)
    }
    val total = liveLinkSplit(paths)
    val sessionSplit = if (total.total > 0) splitText(total.wifi, total.cellular, total.other) else null

    val short = listOfNotNull(rateLine, nowSplit).joinToString(" · ")
    val expanded = listOfNotNull(
        rateLine,
        "Now: " + (nowSplit ?: "idle"),
        "Session: ↓ ${fmtSize(stats.bytesRx)} · ↑ ${fmtSize(stats.bytesTx)}" +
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
