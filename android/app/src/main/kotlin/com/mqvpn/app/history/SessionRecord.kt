// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

/** How a recorded session ended. */
enum class EndReason {
    /** Disconnected normally (user, or the service stopped cleanly). */
    DISCONNECTED,

    /** Ended in [com.mqvpn.sdk.core.model.MqvpnState.Error]; see [SessionRecord.errorText]. */
    ERROR,

    /** The app process died mid-session; recovered from the last checkpoint. */
    INTERRUPTED,
}

/**
 * Bytes carried by one interface over the whole session, and how long it was
 * up (ACTIVE or DEGRADED) while the session was connected.
 */
data class PathTotal(val iface: String, val bytesRx: Long, val bytesTx: Long, val activeMs: Long = 0)

/**
 * One finished VPN session, as shown in the Statistics history.
 * Pure data — no Android types, so it round-trips through [SessionHistoryCodec] in JVM tests.
 */
data class SessionRecord(
    val startMs: Long,
    val endMs: Long,
    val endReason: EndReason,
    val errorText: String? = null,
    /** Server address as configured when the session started. */
    val server: String = "",
    /** Settings that shape throughput, e.g. "Throughput · TCP boost · Reorder". */
    val mode: String = "",
    /** Time spent Connected (reconnect outages excluded). */
    val connectedMs: Long = 0,
    val bytesRx: Long = 0,
    val bytesTx: Long = 0,
    val paths: List<PathTotal> = emptyList(),
    /** Highest 1-second rate seen, bits per second. */
    val peakDlBps: Long = 0,
    val peakUlBps: Long = 0,
    val avgSrttMs: Int? = null,
    val minSrttMs: Int? = null,
    /** Datagram loss as a fraction (0.02 = 2 %); null when nothing was sent. */
    val lossFraction: Double? = null,
    val reconnects: Int = 0,
) {
    /** Average rate over the connected time, bits per second. */
    val avgDlBps: Long get() = if (connectedMs > 0) bytesRx * 8_000 / connectedMs else 0
    val avgUlBps: Long get() = if (connectedMs > 0) bytesTx * 8_000 / connectedMs else 0
}
