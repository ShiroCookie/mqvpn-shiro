// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import com.mqvpn.sdk.core.model.PathInfo

/** The kind of link a path interface is, for the Wi-Fi / cellular split. */
enum class LinkKind { WIFI, CELLULAR, OTHER }

/** Path names are "<type>-<n>" (NetworkMonitor.networkName); legacy kernel prefixes kept. */
fun linkKindOf(iface: String): LinkKind = when {
    iface.startsWith("wifi") || iface.startsWith("wlan") -> LinkKind.WIFI
    iface.startsWith("cellular") || iface.startsWith("rmnet") || iface.startsWith("ccmni") -> LinkKind.CELLULAR
    else -> LinkKind.OTHER // ethernet, bluetooth, unknown
}

/** Bytes (down + up) per link kind. */
data class LinkSplit(val wifi: Long = 0, val cellular: Long = 0, val other: Long = 0) {
    val total: Long get() = wifi + cellular + other

    /** Share of [kind] in 0..1; 0 when nothing was carried. */
    fun share(kind: LinkKind): Double {
        val t = total
        if (t <= 0) return 0.0
        return when (kind) {
            LinkKind.WIFI -> wifi
            LinkKind.CELLULAR -> cellular
            LinkKind.OTHER -> other
        }.toDouble() / t
    }

    fun bytesOf(kind: LinkKind): Long = when (kind) {
        LinkKind.WIFI -> wifi
        LinkKind.CELLULAR -> cellular
        LinkKind.OTHER -> other
    }

    operator fun plus(o: LinkSplit) = LinkSplit(wifi + o.wifi, cellular + o.cellular, other + o.other)

    companion object {
        fun of(entries: List<Triple<String, Long, Long>>): LinkSplit = entries.fold(LinkSplit()) { acc, (iface, rx, tx) ->
            val b = rx + tx
            when (linkKindOf(iface)) {
                LinkKind.WIFI -> acc.copy(wifi = acc.wifi + b)
                LinkKind.CELLULAR -> acc.copy(cellular = acc.cellular + b)
                LinkKind.OTHER -> acc.copy(other = acc.other + b)
            }
        }
    }
}

/** Down + up bytes of a finished session per link kind. */
fun SessionRecord.linkSplit(): LinkSplit = LinkSplit.of(paths.map { Triple(it.iface, it.bytesRx, it.bytesTx) })

/** Down bytes only, per link kind (how the downloads were spread). */
fun SessionRecord.downloadSplit(): LinkSplit = LinkSplit.of(paths.map { Triple(it.iface, it.bytesRx, 0L) })

/** Time each link kind was up during the session (longest interface of each kind). */
fun SessionRecord.activeMsOf(kind: LinkKind): Long =
    paths.filter { linkKindOf(it.iface) == kind }.maxOfOrNull { it.activeMs } ?: 0L

/** The running connection's split from the live path counters. */
fun liveLinkSplit(paths: List<PathInfo>): LinkSplit = LinkSplit.of(paths.map { Triple(it.iface, it.bytesRx, it.bytesTx) })

/** Totals over the sessions that started at or after a point in time. */
data class UsageSummary(
    val sessions: Int,
    val connectedMs: Long,
    val bytesRx: Long,
    val bytesTx: Long,
    val split: LinkSplit,
    val peakDlBps: Long,
) {
    /** Average download rate over connected time, bits per second. */
    val avgDlBps: Long get() = if (connectedMs > 0) bytesRx * 8_000 / connectedMs else 0

    companion object {
        fun of(records: List<SessionRecord>, fromMs: Long): UsageSummary {
            val rs = records.filter { it.startMs >= fromMs }
            return UsageSummary(
                sessions = rs.size,
                connectedMs = rs.sumOf { it.connectedMs },
                bytesRx = rs.sumOf { it.bytesRx },
                bytesTx = rs.sumOf { it.bytesTx },
                split = rs.fold(LinkSplit()) { acc, r -> acc + r.linkSplit() },
                peakDlBps = rs.maxOfOrNull { it.peakDlBps } ?: 0L,
            )
        }
    }
}
