// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import com.mqvpn.sdk.core.model.PathInfo

/** Why a connected Wi-Fi carries nothing, for the Paths screen. */
enum class WifiReason(val text: String) {
    LOGIN("Waiting for the Wi-Fi login"),
    CHECKING("Android is still checking this Wi-Fi"),
    NO_INTERNET("Connected, but no internet over this Wi-Fi"),
    NO_SERVER("Internet works, but the mqvpn server does not answer over this Wi-Fi"),
}

/**
 * Finds Wi-Fi paths nothing comes through any more, from the path list alone: not usable
 * (pending, degraded, closed), or sent on without any answer, for [AFTER_MS]. A login that
 * ran out looks like this; Android often does not notice. Pure, one thread.
 */
internal class WifiStall {
    private class Seen(var rx: Long, var tx: Long, var badSince: Long?)

    private val seen = mutableMapOf<String, Seen>()

    /** Since when a path is in doubt, stalled or not yet; null = all fine. */
    var doubtSince: Long? = null
        private set

    /** Names of the Wi-Fi paths that are stalled at [now] (ms, monotonic). */
    fun feed(paths: List<PathInfo>, now: Long): Set<String> {
        val wifi = paths.filter { it.iface.startsWith("wifi") }
        seen.keys.retainAll(wifi.map { it.iface }.toSet())
        val stalled = mutableSetOf<String>()
        for (p in wifi) {
            val s = seen.getOrPut(p.iface) { Seen(p.bytesRx, p.bytesTx, null) }
            val usable = p.status == ACTIVE || p.status == STANDBY
            val answered = p.bytesRx != s.rx
            val sent = p.bytesTx != s.tx
            s.badSince = when {
                usable && answered -> null
                !usable || sent -> s.badSince ?: now
                else -> s.badSince
            }
            s.rx = p.bytesRx
            s.tx = p.bytesTx
            if (s.badSince?.let { now - it >= AFTER_MS } == true) stalled += p.iface
        }
        doubtSince = seen.values.mapNotNull { it.badSince }.minOrNull()
        return stalled
    }

    companion object {
        const val AFTER_MS = 8_000L
        private const val ACTIVE = 1 // see pathStatusName in EventLog.kt
        private const val STANDBY = 3
        const val CLOSED = 4
    }
}
