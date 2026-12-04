// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.VpnStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SessionHistoryTest {

    private val sec = 1_000_000_000L

    private fun path(iface: String, rx: Long, tx: Long) = PathInfo(0, 1, iface, tx, rx, 20)

    @Test
    fun accumulatesTotalsPeaksAndPerPathSplit() {
        val a = SessionAccumulator(startMs = 1000, server = "vpn.example.org:8443", mode = "Throughput")
        a.onTick(0, VpnStats(bytesRx = 0, bytesTx = 0, srttMs = 30), listOf(path("wlan0", 0, 0), path("rmnet_data1", 0, 0)))
        // 1 s: 1.25 MB down = 10 Mbit/s
        a.onTick(sec, VpnStats(bytesRx = 1_250_000, bytesTx = 125_000, srttMs = 50),
            listOf(path("wlan0", 500_000, 50_000), path("rmnet_data1", 750_000, 75_000)))
        // 1 s: 2.5 MB more = 20 Mbit/s peak
        a.onTick(2 * sec, VpnStats(bytesRx = 3_750_000, bytesTx = 250_000, srttMs = 40),
            listOf(path("wlan0", 1_500_000, 100_000), path("rmnet_data1", 2_250_000, 150_000)))

        val r = a.snapshot(endMs = 5000, reason = EndReason.DISCONNECTED)
        assertEquals(3_750_000, r.bytesRx)
        assertEquals(250_000, r.bytesTx)
        assertEquals(2000, r.connectedMs)
        assertEquals(20_000_000, r.peakDlBps)
        assertEquals(15_000_000, r.avgDlBps) // 3.75 MB * 8 / 2 s
        assertEquals(40, r.avgSrttMs)
        assertEquals(30, r.minSrttMs)
        assertEquals(
            listOf(PathTotal("wlan0", 1_500_000, 100_000, 2000), PathTotal("rmnet_data1", 2_250_000, 150_000, 2000)),
            r.paths,
        )
    }

    @Test
    fun tcpBoostTrafficCountsViaPathCounters() {
        // TCP boost downloads never reach VpnStats.bytesRx (DATAGRAM only)
        val a = SessionAccumulator(0, "", "")
        a.onTick(0, VpnStats(bytesRx = 0, bytesTx = 0), listOf(path("wlan0", 0, 0)))
        a.onTick(sec, VpnStats(bytesRx = 10_000, bytesTx = 5_000), listOf(path("wlan0", 4_000_000, 6_000)))
        val r = a.snapshot(endMs = 2000, reason = EndReason.DISCONNECTED)
        assertEquals(4_000_000, r.bytesRx)
        assertEquals(6_000, r.bytesTx)
        assertEquals(32_000_000, r.peakDlBps)
        assertEquals(32_000_000, r.avgDlBps)
    }

    @Test
    fun counterResetOnReconnectKeepsEarlierBytes() {
        val a = SessionAccumulator(0, "", "")
        a.onTick(0, VpnStats(bytesRx = 0), emptyList())
        a.onTick(sec, VpnStats(bytesRx = 5_000_000), emptyList())
        a.onReconnect()
        a.onTick(10 * sec, VpnStats(bytesRx = 1_000), emptyList()) // new tunnel: counter restarted
        a.onTick(11 * sec, VpnStats(bytesRx = 2_000_000), emptyList())
        val r = a.snapshot(0, EndReason.DISCONNECTED)
        assertEquals(7_000_000, r.bytesRx)
        assertEquals(1, r.reconnects)
        assertEquals(2000, r.connectedMs) // outage (1 s .. 10 s) not counted
        assertEquals(40_000_000, r.peakDlBps)
    }

    @Test
    fun longGapIsNotCountedAsConnectedTimeOrRate() {
        val a = SessionAccumulator(0, "", "")
        a.onTick(0, VpnStats(bytesRx = 0), emptyList())
        a.onTick(60 * sec, VpnStats(bytesRx = 60_000_000), emptyList()) // device slept
        val r = a.snapshot(0, EndReason.DISCONNECTED)
        assertEquals(0, r.connectedMs)
        assertEquals(0, r.peakDlBps)
        assertEquals(60_000_000, r.bytesRx) // bytes still counted
    }

    @Test
    fun lossFractionFromDatagrams() {
        val a = SessionAccumulator(0, "", "")
        a.onTick(0, VpnStats(dgramSent = 0, dgramLost = 0), emptyList())
        a.onTick(sec, VpnStats(dgramSent = 1000, dgramLost = 20), emptyList())
        assertEquals(0.02, a.snapshot(0, EndReason.DISCONNECTED).lossFraction!!, 1e-9)
        assertNull(SessionAccumulator(0, "", "").snapshot(0, EndReason.DISCONNECTED).lossFraction)
    }

    @Test
    fun codecRoundTripsIncludingAwkwardText() {
        val r = SessionRecord(
            startMs = 1, endMs = 2, endReason = EndReason.ERROR, errorText = "tls:\tbad\ncert \\ x=y",
            server = "a.b:8443", mode = "Throughput · TCP boost", connectedMs = 3, bytesRx = 4, bytesTx = 5,
            paths = listOf(PathTotal("wlan0", 6, 7), PathTotal("rmnet_data1", 8, 9)),
            peakDlBps = 10, peakUlBps = 11, avgSrttMs = 12, minSrttMs = 13, lossFraction = 0.5, reconnects = 2,
        )
        val line = SessionHistoryCodec.encode(r)
        assertTrue(!line.contains('\n'))
        assertEquals(r, SessionHistoryCodec.decode(line))
        val minimal = SessionRecord(1, 2, EndReason.DISCONNECTED)
        assertEquals(minimal, SessionHistoryCodec.decode(SessionHistoryCodec.encode(minimal)))
    }

    @Test
    fun codecRejectsGarbageAndIgnoresUnknownKeys() {
        assertNull(SessionHistoryCodec.decode(""))
        assertNull(SessionHistoryCodec.decode("v9\tstart=1"))
        assertNull(SessionHistoryCodec.decode("v1\tstart=x\tend=2\treason=ERROR"))
        assertNull(SessionHistoryCodec.decode("v1\tstart=1\tend=2\treason=NOPE"))
        val r = SessionHistoryCodec.decode("v1\tstart=1\tend=2\treason=DISCONNECTED\tfuture=42")
        assertEquals(SessionRecord(1, 2, EndReason.DISCONNECTED), r)
    }

    @Test
    fun storeAddsTrimsRecoversAndClears() {
        val dir = Files.createTempDirectory("hist").toFile()
        val store = SessionHistoryStore(dir, maxRecords = 3)
        assertTrue(store.load().isEmpty())
        for (i in 1..5) store.add(SessionRecord(i.toLong(), i + 1L, EndReason.DISCONNECTED))
        assertEquals(listOf(3L, 4L, 5L), store.load().map { it.startMs })

        // a process that died mid-session left a checkpoint
        store.saveOngoing(SessionRecord(6, 7, EndReason.DISCONNECTED, bytesRx = 99))
        val recovered = store.recoverOngoing()
        assertEquals(listOf(4L, 5L, 6L), recovered.map { it.startMs })
        assertEquals(EndReason.INTERRUPTED, recovered.last().endReason)
        assertEquals(99, recovered.last().bytesRx)
        assertEquals(recovered, SessionHistoryStore(dir, 3).recoverOngoing()) // checkpoint consumed once

        store.clear()
        assertTrue(store.load().isEmpty())
        dir.deleteRecursively()
    }
    @Test
    fun activeTimeCountsOnlyIntervalsAPathWasUp() {
        val a = SessionAccumulator(0, "", "")
        val wifiUp = PathInfo(1, 1, "wifi-1", 0, 0, 20)
        val cellUp = PathInfo(2, 1, "cellular-2", 0, 0, 50)
        val cellPending = cellUp.copy(status = 0)
        a.onTick(0, VpnStats(), listOf(wifiUp, cellPending))
        a.onTick(sec, VpnStats(), listOf(wifiUp, cellUp))     // cell was pending in [0,1s]
        a.onTick(2 * sec, VpnStats(), listOf(wifiUp, cellUp)) // both up in [1s,2s]
        val r = a.snapshot(0, EndReason.DISCONNECTED)
        assertEquals(2000, r.activeMsOf(LinkKind.WIFI))
        assertEquals(1000, r.activeMsOf(LinkKind.CELLULAR))
    }

    @Test
    fun codecStillReadsPathsWithoutActiveTime() {
        val r = SessionHistoryCodec.decode("v1\tstart=1\tend=2\treason=DISCONNECTED\tpaths=wlan0:6:7,rmnet0:8:9")
        assertEquals(listOf(PathTotal("wlan0", 6, 7, 0), PathTotal("rmnet0", 8, 9, 0)), r!!.paths)
        assertNull(SessionHistoryCodec.decode("v1\tstart=1\tend=2\treason=DISCONNECTED\tpaths=wlan0:6"))
    }

    @Test
    fun linkSplitAndUsageSummary() {
        assertEquals(LinkKind.WIFI, linkKindOf("wifi-3"))
        assertEquals(LinkKind.CELLULAR, linkKindOf("cellular-1"))
        assertEquals(LinkKind.CELLULAR, linkKindOf("rmnet_data0"))
        assertEquals(LinkKind.OTHER, linkKindOf("bluetooth-1"))

        val day = 86_400_000L
        val old = SessionRecord(0, 1, EndReason.DISCONNECTED, connectedMs = 1000, bytesRx = 999,
            paths = listOf(PathTotal("wifi-1", 999, 0)))
        val s1 = SessionRecord(10 * day, 10 * day + 1, EndReason.DISCONNECTED, connectedMs = 8_000,
            bytesRx = 80_000_000, bytesTx = 20_000_000, peakDlBps = 150_000_000,
            paths = listOf(PathTotal("wifi-1", 60_000_000, 15_000_000), PathTotal("cellular-2", 20_000_000, 5_000_000)))
        val s2 = SessionRecord(11 * day, 11 * day + 1, EndReason.ERROR, connectedMs = 2_000,
            bytesRx = 20_000_000, peakDlBps = 90_000_000,
            paths = listOf(PathTotal("wifi-3", 0, 0), PathTotal("cellular-4", 20_000_000, 0)))

        assertEquals(0.75, s1.linkSplit().share(LinkKind.WIFI), 1e-9)
        assertEquals(0.25, s1.downloadSplit().share(LinkKind.CELLULAR), 1e-9)
        assertEquals(0.0, LinkSplit().share(LinkKind.WIFI), 0.0)

        val u = UsageSummary.of(listOf(old, s1, s2), fromMs = 5 * day)
        assertEquals(2, u.sessions)
        assertEquals(100_000_000, u.bytesRx)
        assertEquals(75_000_000, u.split.wifi)
        assertEquals(45_000_000, u.split.cellular)
        assertEquals(150_000_000, u.peakDlBps)
        assertEquals(80_000_000, u.avgDlBps) // 100 MB * 8 / 10 s
    }
}
