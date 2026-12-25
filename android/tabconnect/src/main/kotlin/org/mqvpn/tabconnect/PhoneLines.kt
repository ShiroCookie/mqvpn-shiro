// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

/** One connection of the phone (Wi-Fi, mobile, …) as its gateway reports it. */
data class PhoneLine(val id: String, val status: Int, val rx: Long, val tx: Long, val rttMs: Int) {
    val name get() = when (id.substringBefore('-')) {
        "wifi" -> "Wi-Fi"
        "cellular" -> "Mobile"
        "ethernet" -> "Ethernet"
        "bluetooth" -> "Bluetooth"
        else -> id
    }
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
        fun parse(text: String): List<PhoneLine>? {
            val l = text.trimEnd().lines()
            if (l.first() != ASK) return null
            return l.drop(1).mapNotNull {
                val f = it.split(' ')
                if (f.size < 5) return@mapNotNull null
                PhoneLine(
                    f[0], f[1].toIntOrNull() ?: return@mapNotNull null, f[2].toLongOrNull() ?: return@mapNotNull null,
                    f[3].toLongOrNull() ?: return@mapNotNull null, f[4].toIntOrNull() ?: return@mapNotNull null,
                )
            }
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
