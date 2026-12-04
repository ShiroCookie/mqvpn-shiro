// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.VpnStats

/**
 * Folds the 1 Hz samples of one session into a [SessionRecord].
 * Pure logic — no coroutines, no Android types. Single-writer (the recorder).
 *
 * The native counters restart from zero whenever the tunnel is rebuilt (a
 * reconnect inside one user session), so every counter goes through
 * [Counter], which carries the previous run's value over a reset instead of
 * losing it.
 */
class SessionAccumulator(
    private val startMs: Long,
    private val server: String,
    private val mode: String,
) {
    private class Counter {
        private var base = 0L
        private var last: Long? = null

        /** Feeds a cumulative reading; returns the increase since the last one (0 on a reset). */
        fun update(v: Long): Long {
            val prev = last
            last = v
            return when {
                prev == null -> 0L
                v < prev -> { base += prev; 0L } // counter restarted: keep what it had counted
                else -> v - prev
            }
        }

        val total: Long get() = base + (last ?: 0L)
    }

    private val rx = Counter()
    private val tx = Counter()
    private val sent = Counter()
    private val lost = Counter()
    private val pathRx = linkedMapOf<String, Counter>()
    private val pathTx = linkedMapOf<String, Counter>()
    private val pathActiveMs = linkedMapOf<String, Long>()
    private var lastUpIfaces: Set<String> = emptySet()

    private var lastNanos: Long? = null
    private var connectedMs = 0L
    private var peakDl = 0L
    private var peakUl = 0L
    private var srttSum = 0L
    private var srttCount = 0L
    private var srttMin: Int? = null
    private var reconnects = 0

    /**
     * One sample while Connected. [nowNanos] is monotonic and drives rates and
     * connected time; a gap over [MAX_TICK_GAP_NANOS] (device asleep, ticker
     * paused) re-baselines instead of being counted.
     */
    fun onTick(nowNanos: Long, stats: VpnStats, paths: List<PathInfo>) {
        val prevNanos = lastNanos
        lastNanos = nowNanos
        // VpnStats.bytesRx/Tx count only DATAGRAM traffic: TCP boost (streams)
        // is missing there, but not in the path counters. Rates and peaks take
        // whichever saw more.
        var dRx = rx.update(stats.bytesRx)
        var dTx = tx.update(stats.bytesTx)
        sent.update(stats.dgramSent)
        lost.update(stats.dgramLost)
        var pRx = 0L
        var pTx = 0L
        paths.groupBy { it.iface }.forEach { (iface, ps) ->
            pRx += pathRx.getOrPut(iface) { Counter() }.update(ps.sumOf { it.bytesRx })
            pTx += pathTx.getOrPut(iface) { Counter() }.update(ps.sumOf { it.bytesTx })
        }
        dRx = maxOf(dRx, pRx)
        dTx = maxOf(dTx, pTx)
        if (stats.srttMs > 0) {
            srttSum += stats.srttMs
            srttCount++
            srttMin = minOf(srttMin ?: stats.srttMs, stats.srttMs)
        }
        // credit the interval to the paths that were up at its start
        val upNow = paths.filter { it.status == STATUS_ACTIVE || it.status == STATUS_DEGRADED }
            .map { it.iface }.toSet()
        val upBefore = lastUpIfaces
        lastUpIfaces = upNow
        if (prevNanos == null) return
        val dt = nowNanos - prevNanos
        if (dt <= 0 || dt > MAX_TICK_GAP_NANOS) return
        connectedMs += dt / 1_000_000
        upBefore.forEach { pathActiveMs[it] = (pathActiveMs[it] ?: 0L) + dt / 1_000_000 }
        peakDl = maxOf(peakDl, (dRx * 8.0 * NANOS_PER_SEC / dt).toLong())
        peakUl = maxOf(peakUl, (dTx * 8.0 * NANOS_PER_SEC / dt).toLong())
    }

    /** The tunnel dropped and is being rebuilt; the next tick starts a fresh interval. */
    fun onReconnect() {
        reconnects++
        lastNanos = null
        lastUpIfaces = emptySet()
    }

    /** Ticks paused (handshake or outage); the next tick re-baselines its interval. */
    fun pause() {
        lastNanos = null
        lastUpIfaces = emptySet()
    }

    fun snapshot(endMs: Long, reason: EndReason, errorText: String? = null): SessionRecord {
        val sentTotal = sent.total
        return SessionRecord(
            startMs = startMs,
            endMs = endMs,
            endReason = reason,
            errorText = errorText,
            server = server,
            mode = mode,
            connectedMs = connectedMs,
            // see onTick: the path counters include TCP boost
            bytesRx = maxOf(rx.total, pathRx.values.sumOf { it.total }),
            bytesTx = maxOf(tx.total, pathTx.values.sumOf { it.total }),
            paths = pathRx.keys.map {
                PathTotal(it, pathRx.getValue(it).total, pathTx.getValue(it).total, pathActiveMs[it] ?: 0L)
            }.filter { it.bytesRx > 0 || it.bytesTx > 0 || it.activeMs > 0 },
            peakDlBps = peakDl,
            peakUlBps = peakUl,
            avgSrttMs = if (srttCount > 0) (srttSum / srttCount).toInt() else null,
            minSrttMs = srttMin,
            lossFraction = if (sentTotal > 0) lost.total.toDouble() / sentTotal else null,
            reconnects = reconnects,
        )
    }

    private companion object {
        const val NANOS_PER_SEC = 1_000_000_000.0
        const val STATUS_ACTIVE = 1 // MQVPN_PATH_ACTIVE
        const val STATUS_DEGRADED = 2 // MQVPN_PATH_DEGRADED
        const val MAX_TICK_GAP_NANOS = 5_000_000_000L
    }
}
