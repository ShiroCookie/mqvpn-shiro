// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import com.mqvpn.app.service.LiveRates
import com.mqvpn.app.service.LiveTotals
import com.mqvpn.app.service.RateMeter
import com.mqvpn.app.service.notificationText
import com.mqvpn.sdk.core.model.PathInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationStatsTest {

    private fun path(h: Long, iface: String, rx: Long, tx: Long) = PathInfo(h, 1, iface, tx, rx, 20)
    private val sec = 1_000_000_000L

    @Test
    fun `first sample has no window`() {
        assertNull(RateMeter().sample(0, emptyList()))
    }

    @Test
    fun `rates come from the path counters, so TCP boost traffic counts`() {
        val m = RateMeter()
        m.sample(0, listOf(path(1, "wifi-1", 0, 0), path(2, "cellular-1", 0, 0)))
        val r = m.sample(
            2 * sec,
            listOf(path(1, "wifi-1", 7_500_000, 500_000), path(2, "cellular-1", 2_500_000, 500_000)),
        )!!
        assertEquals(40_000_000L, r.downBps)
        assertEquals(4_000_000L, r.upBps)
        assertEquals(32_000_000L, r.wifiBps)
        assertEquals(12_000_000L, r.cellularBps)
    }

    @Test
    fun `counters going backwards and new paths give no rate spike`() {
        val m = RateMeter()
        m.sample(0, listOf(path(1, "wifi-1", 5_000, 0)))
        val r = m.sample(sec, listOf(path(1, "wifi-1", 10, 0), path(9, "cellular-2", 99_999, 0)))!!
        assertEquals(0L, r.downBps)
        assertEquals(0L, r.linkBps)
    }

    @Test
    fun `totals keep a path that went away`() {
        val m = RateMeter()
        m.sample(0, listOf(path(1, "wifi-1", 1_000, 100), path(2, "cellular-1", 500, 50)))
        m.sample(sec, listOf(path(1, "wifi-1", 3_000, 200), path(2, "cellular-1", 700, 50)))
        m.sample(2 * sec, listOf(path(2, "cellular-1", 900, 60))) // Wi-Fi gone
        assertEquals(LiveTotals(rx = 3_900, tx = 260, wifi = 3_200, cellular = 960, other = 0), m.totals)
    }

    @Test
    fun `text shows rates, live split and session totals`() {
        val t = notificationText(
            LiveRates(downBps = 45_200_000, upBps = 3_100_000, wifiBps = 36_000_000, cellularBps = 14_000_000, otherBps = 0),
            LiveTotals(rx = 1_520_000_000, tx = 80_000_000, wifi = 1_260_000_000, cellular = 340_000_000),
        )
        assertEquals("↓ 45.2 Mbit/s · ↑ 3.1 Mbit/s · Wi-Fi 72 % · Cellular 28 %", t.short)
        val lines = t.expanded.lines()
        assertEquals("Now: Wi-Fi 72 % · Cellular 28 %", lines[1])
        assertEquals("Session: ↓ 1.52 GB · ↑ 80 MB · Wi-Fi 79 % · Cellular 21 %", lines[2])
    }

    @Test
    fun `idle link shows no live split`() {
        val t = notificationText(LiveRates(800, 400, 600, 600, 0), LiveTotals())
        assertEquals("↓ 1 kbit/s · ↑ 0 kbit/s", t.short)
        assertTrue(t.expanded.contains("Now: idle"))
    }
}
