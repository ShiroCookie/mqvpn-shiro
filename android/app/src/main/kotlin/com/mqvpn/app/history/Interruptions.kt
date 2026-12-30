// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import com.mqvpn.app.ui.ifaceDisplayName
import com.mqvpn.sdk.core.model.PathInfo

/**
 * Something that was up went away: one line ("Wi-Fi") or, with [line] null, the whole tunnel.
 * [endMs] null = still away. [before] / [after]: the lines that were up around a tunnel outage.
 */
data class Interruption(
    val startMs: Long,
    val endMs: Long? = null,
    val line: String? = null,
    val before: Set<String> = emptySet(),
    val after: Set<String> = emptySet(),
)

/** The running session with everything since its start: a reconnect or a lost line takes nothing away. */
data class LiveSession(val record: SessionRecord, val interruptions: List<Interruption> = emptyList())

/**
 * Notes when the tunnel or one of its lines went away and came back. Pure logic, single writer
 * (the recorder). Lines are kinds ("Wi-Fi"), not networks: another Wi-Fi is Wi-Fi again.
 */
class InterruptionLog(private val max: Int = 50) {
    private val list = ArrayDeque<Interruption>() // oldest first
    private var up: Set<String> = emptySet()
    private var settleUntil = 0L
    private var lostAt = 0L

    /** Newest first. */
    fun items(): List<Interruption> = list.reversed()

    /** Also called for every further state of the same outage. */
    fun onTunnelLost(nowMs: Long) {
        if (list.any { it.line == null && it.endMs == null }) return
        lostAt = nowMs
        add(Interruption(nowMs, before = up))
    }

    fun onTunnelBack(nowMs: Long) {
        if (list.none { it.line == null && it.endMs == null }) return
        closeAll(nowMs) { it.line == null }
        settleUntil = nowMs + SETTLE_MS // the lines come up one after the other
    }

    fun onPaths(paths: List<PathInfo>, nowMs: Long) {
        val now = paths.filter { it.status in UP }.mapTo(LinkedHashSet()) { ifaceDisplayName(it.iface) }
        if (settleUntil > 0) {
            val i = list.indexOfLast { it.line == null }
            if (i >= 0) list[i] = list[i].copy(after = now)
            if (nowMs < settleUntil && !now.containsAll(up)) return
            settleUntil = 0
            (up - now).forEach { add(Interruption(lostAt, line = it)) }
        } else {
            (up - now).forEach { add(Interruption(nowMs, line = it)) }
        }
        closeAll(nowMs) { it.line in now }
        up = now
    }

    private fun closeAll(nowMs: Long, which: (Interruption) -> Boolean) {
        for (i in list.indices) if (list[i].endMs == null && which(list[i])) list[i] = list[i].copy(endMs = nowMs)
    }

    private fun add(i: Interruption) {
        list.addLast(i)
        while (list.size > max) list.removeFirst()
    }

    private companion object {
        val UP = 1..3 // active, degraded, standby (resting on purpose)
        const val SETTLE_MS = 5_000L
    }
}
