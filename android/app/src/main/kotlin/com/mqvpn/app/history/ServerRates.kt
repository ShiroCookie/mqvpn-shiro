// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import com.mqvpn.sdk.core.model.ServerStats

/** What the server did between two answers, on one line; [loss] is null when it sent nothing. */
data class ServerLineRate(val line: ServerStats.Line, val bps: Long, val sent: Long, val lost: Long, val resentBytes: Long) {
    val loss: Double? get() = if (sent > 0) lost.toDouble() / sent else null
}

/** [cpuPercent]: of one core of the server; [ms]: the time between the two answers. */
data class ServerRates(val stats: ServerStats, val ms: Long, val cpuPercent: Long, val lines: List<ServerLineRate>) {
    companion object {
        /** Null for the first answer, and for the same answer seen twice. */
        fun between(a: ServerStats?, b: ServerStats?): ServerRates? {
            if (a == null || b == null || b.nowUs <= a.nowUs) return null
            val us = b.nowUs - a.nowUs
            return ServerRates(
                b, us / 1000, ((b.cpuUs - a.cpuUs) * 100 / us).coerceAtLeast(0),
                b.lines.map { l ->
                    // counters start again after a reconnect
                    val p = a.lines.firstOrNull { it.handle == l.handle }?.takeIf { l.bytesTx >= it.bytesTx && l.pktSent >= it.pktSent } ?: l
                    ServerLineRate(
                        l, (l.bytesTx - p.bytesTx) * 8_000_000 / us, l.pktSent - p.pktSent,
                        (l.pktLost - p.pktLost).coerceAtLeast(0), (l.resentBytes - p.resentBytes).coerceAtLeast(0),
                    )
                },
            )
        }
    }
}
