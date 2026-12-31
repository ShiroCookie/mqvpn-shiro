// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.sdk.core.model

/** What the server says about its side of this connection. Counters run since the line came up. */
data class ServerStats(
    val version: String,
    /** The server's clock when it answered; [cpuUs] is the CPU time its process has used by then. */
    val nowUs: Long,
    val cpuUs: Long,
    /** mqvpn_cc_t */
    val cc: Int,
    val scheduler: MqvpnConfig.Scheduler?,
    val lines: List<Line>,
) {
    data class Line(
        /** Of the phone's path, -1 if the phone has none for it. */
        val handle: Long,
        val srttUs: Long,
        val minRttUs: Long,
        val cwnd: Long,
        val inFlight: Long,
        val bytesTx: Long,
        val bytesRx: Long,
        val pktSent: Long,
        val pktLost: Long,
        /** Copies sent on another line because this one was late. */
        val resentBytes: Long,
    )

    /** How the server controls its speed, by the name the server's config uses. */
    val ccName: String
        get() = when (cc) {
            0 -> "BBR2"
            1 -> "BBR"
            2 -> "CUBIC"
            3 -> "none"
            4 -> "BBR2 strict"
            5 -> "BBR3"
            else -> "?"
        }

    companion object {
        /** [a]: the layout of NativeBridge.getServerStats. */
        internal fun of(version: String, a: LongArray) = ServerStats(
            version, a[0], a[1], a[2].toInt(),
            MqvpnConfig.Scheduler.entries.firstOrNull { it.native == a[3].toInt() },
            (4..a.size - 10 step 10).map { i ->
                Line(a[i], a[i + 1], a[i + 2], a[i + 3], a[i + 4], a[i + 5], a[i + 6], a[i + 7], a[i + 8], a[i + 9])
            },
        )
    }
}
