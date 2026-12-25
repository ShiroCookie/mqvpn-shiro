// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import java.util.Locale

data class Rate(val atMs: Long, val down: Long, val up: Long) // bits per second

/** Turns the tunnel's byte counters into the last [WINDOW_MS] of speeds. */
class Rates {
    val samples = ArrayDeque<Rate>()
    var peakDown = 0L
        private set
    var peakUp = 0L
        private set
    private var session = -1
    private var last: Triple<Long, Long, Long>? = null // ms, rx, tx

    /** [session]: number of the tunnel the counters belong to; [nowMs]: a monotonic clock. */
    fun add(session: Int, rx: Long, tx: Long, nowMs: Long) {
        if (session != this.session) {
            this.session = session
            samples.clear()
            last = null
            peakDown = 0
            peakUp = 0
        }
        val p = last
        if (p != null && nowMs <= p.first) return
        last = Triple(nowMs, rx, tx)
        // after a pause (screen left) the average over it says nothing about now
        if (p != null && nowMs - p.first <= GAP_MS && rx >= p.second && tx >= p.third) {
            val dt = nowMs - p.first
            val r = Rate(nowMs, (rx - p.second) * 8000 / dt, (tx - p.third) * 8000 / dt)
            samples.addLast(r)
            peakDown = maxOf(peakDown, r.down)
            peakUp = maxOf(peakUp, r.up)
        }
        while (samples.isNotEmpty() && samples.first().atMs < nowMs - WINDOW_MS) samples.removeFirst()
    }

    companion object {
        const val WINDOW_MS = 60_000L
        const val GAP_MS = 2_500L
    }
}

/** Round up to 1/2/5 × 10^n, at least 10 Kbps (same axis as the phone app's charts). */
fun ceilNice(bps: Long): Long {
    var scale = 10_000L
    while (true) {
        for (m in longArrayOf(1, 2, 5)) if (bps <= scale * m) return scale * m
        scale *= 10
    }
}

fun formatBps(bps: Long): String = si(bps, "bps", "Kbps", "Mbps", "Gbps")
fun formatBytes(b: Long): String = si(b, "B", "KB", "MB", "GB")

private fun si(v: Long, vararg units: String): String {
    var x = v.toDouble()
    var i = 0
    while (x >= 1000 && i < units.lastIndex) {
        x /= 1000
        i++
    }
    return String.format(Locale.US, if (i == 0) "%.0f %s" else "%.1f %s", x, units[i])
}

fun formatAge(s: Long): String = when {
    s < 60 -> "$s s ago"
    s < 3600 -> "${s / 60} min ago"
    else -> "${s / 3600} h ago"
}
