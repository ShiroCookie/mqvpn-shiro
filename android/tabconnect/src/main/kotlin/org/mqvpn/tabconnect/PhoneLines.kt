// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import kotlin.math.roundToInt

/** One connection of the phone (Wi-Fi, mobile, …) as its gateway reports it. */
data class PhoneLine(val id: String, val status: Int, val rx: Long, val tx: Long, val rttMs: Int) {
    val name get() = lineName(id.substringBefore('-'))
}

/** Bytes of one kind of line since the phone connected, networks it left included. */
data class LineTotal(val kind: String, val rx: Long, val tx: Long) {
    val name get() = lineName(kind)
}

data class PhoneAnswer(val lines: List<PhoneLine>, val session: List<LineTotal>)

/** What the screen shows of one answer. */
data class PhoneView(val now: List<LineRate>, val session: List<LineTotal>)

private fun lineName(kind: String) = when (kind) {
    "wifi" -> "Wi-Fi"
    "cellular" -> "Cellular"
    "ethernet" -> "Ethernet"
    "bluetooth" -> "Bluetooth"
    else -> kind
}

/** [share]: percent of what all lines carry right now, null = idle. */
data class LineRate(val line: PhoneLine, val down: Long, val up: Long, val share: Int?)

/** The phone's answer to [ASK] (text, see wg_stats in the C core) and the speeds made from it. */
class PhoneLines {
    private var last = emptyMap<String, PhoneLine>()
    private var lastMs = 0L

    /** Speeds since the previous answer; [nowMs]: a monotonic clock. */
    fun add(lines: List<PhoneLine>, nowMs: Long): List<LineRate> {
        val open = lines.filter { it.status != CLOSED }
        val dt = nowMs - lastMs
        val bps = open.map { l ->
            val p = last[l.id]
            // a line that came back counts from 0 again; after a pause the average says nothing
            if (p == null || dt !in 1..GAP_MS || l.rx < p.rx || l.tx < p.tx) 0L to 0L
            else (l.rx - p.rx) * 8000 / dt to (l.tx - p.tx) * 8000 / dt
        }
        last = open.associateBy { it.id }
        lastMs = nowMs
        val sum = bps.sumOf { it.first + it.second }
        return open.zip(bps) { l, (d, u) ->
            LineRate(l, d, u, if (sum >= IDLE_BPS) ((d + u) * 100 / sum).toInt() else null)
        }
    }

    companion object {
        const val PORT = 61821
        const val ASK = "mqs1"
        const val POLL_MS = 2_000L
        /** No answer: an older mqvpn on the phone, or none. */
        const val RETRY_MS = 10_000L
        private const val GAP_MS = 5_000L
        private const val IDLE_BPS = 20_000L
        private const val CLOSED = 4

        /** Null = not such an answer. Fields added later at the end of a line are ignored. */
        fun parse(text: String): PhoneAnswer? {
            val l = text.trimEnd().lines()
            if (l.first() != ASK) return null
            val (session, lines) = l.drop(1).map { it.split(' ') }.partition { it[0] == "session" }
            return PhoneAnswer(lines.mapNotNull(::line), session.mapNotNull(::total))
        }

        private fun total(f: List<String>): LineTotal? {
            if (f.size < 4) return null
            return LineTotal(f[1], f[2].toLongOrNull() ?: return null, f[3].toLongOrNull() ?: return null)
        }

        private fun line(f: List<String>): PhoneLine? {
            if (f.size < 5) return null
            return PhoneLine(
                f[0], f[1].toIntOrNull() ?: return null, f[2].toLongOrNull() ?: return null,
                f[3].toLongOrNull() ?: return null, f[4].toIntOrNull() ?: return null,
            )
        }

        fun describe(t: LineTotal, all: List<LineTotal>): String {
            val sum = all.sumOf { it.rx + it.tx }
            val share = if (sum > 0) "   ${((t.rx + t.tx) * 100.0 / sum).roundToInt()} %" else ""
            return "↓ ${formatBytes(t.rx)}   ↑ ${formatBytes(t.tx)}$share"
        }

        fun describe(r: LineRate): String = when (r.line.status) {
            0 -> "connecting"
            2 -> "not usable right now"
            else -> buildString {
                append("↓ ${formatBps(r.down)}   ↑ ${formatBps(r.up)}")
                r.share?.let { append("   $it %") }
                if (r.line.rttMs > 0) append("   ${r.line.rttMs} ms")
                if (r.line.status == 3) append("   reserve")
            }
        }
    }
}
