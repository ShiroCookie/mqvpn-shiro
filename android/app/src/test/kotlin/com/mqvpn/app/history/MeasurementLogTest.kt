// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import com.mqvpn.app.data.DemoSettings
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.PathDetail
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.ServerStats
import com.mqvpn.sdk.core.model.TunnelInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurementLogTest {
    private val up = MqvpnState.Connected(TunnelInfo("10.0.0.2", 24, "10.0.0.1", 24, 1280))

    private fun path(h: Long, iface: String, rx: Long, tx: Long = 0) = PathInfo(h, 1, iface, tx, rx, 20, "203.0.113.7")
    private fun detail(h: Long, sent: Long, lost: Long, got: Long) = PathDetail(h, 20_400, 15_000, 204_800, 10_240, sent, got, lost)
    private fun cpu(all: Long, engine: Long) = CpuSample(all, mapOf(1 to ThreadSample("main", 0), 2 to ThreadSample("mqvpn-engine", engine)))

    @Test
    fun writesRatesPerLineAndSecond() {
        val log = MeasurementLog()
        log.add(5_000, up, listOf(path(1, "wifi-100", 1_000_000), path(2, "cellular-7", 0)), listOf(detail(1, 10, 1, 100)), cpu(100, 50))
        log.add(
            6_000, up, listOf(path(1, "wifi-100", 26_000_000, 1_250_000), path(2, "cellular-7", 12_500_000)),
            listOf(detail(1, 110, 3, 20_100)), cpu(800, 650),
        )
        val lines = log.report(listOf("head")).lines()
        assertEquals("mqvpn measurement, 1 s", lines[0])
        assertTrue(lines.contains("Wi-Fi: down 200 average, 200 peak; up 10.0 average (Mbps)"))
        assertTrue(lines.contains("Together: down 300 average, 300 peak (Mbps)"))
        assertTrue(lines.contains("1.0,Wi-Fi,Active,200,10.0,20,15,200,10,100,2,20000"))
        assertTrue(lines.contains("1.0,Cellular,Active,100,0.0,20,,,,0,0,0"))
        assertTrue(lines.contains("1.0,phone,Connected,cpu 70%,busiest thread mqvpn-engine 60%"))
    }

    @Test
    fun writesClockAndHeatWhereThePhoneTells() {
        fun at(ms: Long, wait: Long) = CpuSample(
            ms, mapOf(2 to ThreadSample("mqvpn-engine", ms, wait, 7)), mapOf(7 to (1_800L to 3_360L)), "heat status 1,battery 38.5 C",
        )
        val log = MeasurementLog()
        log.add(0, up, emptyList(), emptyList(), at(0, 0))
        log.add(1_000, up, emptyList(), emptyList(), at(700, 50))
        assertTrue(
            log.report(emptyList()).lines().contains(
                "1.0,phone,Connected,cpu 70%,busiest thread mqvpn-engine 70%,waiting for a core 5%,on core 7 at 1800 of 3360 MHz,heat status 1,battery 38.5 C",
            ),
        )
    }

    private fun server(sec: Long, tx: Long, sent: Long, lost: Long, cpuMs: Long) = ServerStats(
        "1.7.4+shiro", sec * 1_000_000, cpuMs * 1000, 5, null,
        listOf(ServerStats.Line(1, 23_000, 9_000, 1_048_576, 524_288, tx, 0, sent, lost, 4096)),
    )

    @Test
    fun writesWhatTheServerSays() {
        val log = MeasurementLog()
        val p = listOf(path(1, "wifi-100", 0))
        log.add(0, up, p, emptyList(), cpu(0, 0), server(100, 5_000, 100, 0, 1_000))
        log.add(1_000, up, p, emptyList(), cpu(0, 0), server(101, 25_005_000, 20_100, 200, 1_400))
        // the same answer again: nothing new to write
        log.add(2_000, up, p, emptyList(), cpu(0, 0), server(101, 25_005_000, 20_100, 200, 1_400))
        // a reconnect: counters start again
        log.add(3_000, up, p, emptyList(), cpu(0, 0), server(103, 10, 1, 0, 1_500))
        val lines = log.report(emptyList()).lines()
        assertTrue(lines.contains("1.0,server to Wi-Fi,,200,,23,9,1024,512,20000,200,,0"))
        assertTrue(lines.contains("1.0,server,cpu 40% of one core"))
        assertFalse(lines.any { it.startsWith("2.0,server") })
        assertTrue(lines.contains("3.0,server to Wi-Fi,,0.0,,23,9,1024,512,0,0,,0"))
        assertTrue(lines.any { it.startsWith("Server: 1.7.4+shiro, speed control BBR3") })
        assertTrue(lines.any { it.startsWith("Server to Wi-Fi: 66.7 average (Mbps), 1.00% lost") })
    }

    @Test
    fun saysSoWhenTheServerIsTooOld() {
        val log = MeasurementLog()
        log.add(0, up, emptyList(), emptyList(), cpu(0, 0))
        log.add(1_000, up, emptyList(), emptyList(), cpu(0, 0))
        assertTrue(log.report(emptyList()).contains("Server: gave no figures"))
    }

    @Test
    fun aReconnectStartsTheCountersAgain() {
        val log = MeasurementLog()
        log.add(0, up, listOf(path(1, "wifi-1", 9_000_000)), listOf(detail(1, 900, 9, 900)), cpu(0, 0))
        log.add(1_000, MqvpnState.Connecting, emptyList(), emptyList(), cpu(0, 0))
        log.add(2_000, up, listOf(path(1, "wifi-1", 4_000_000)), listOf(detail(1, 5, 0, 5)), cpu(0, 0))
        log.add(3_000, up, listOf(path(1, "wifi-1", 1_000)), listOf(detail(1, 1, 0, 1)), cpu(0, 0))
        val text = log.report(emptyList())
        assertTrue(text.contains("1.0,phone,Connecting"))
        assertTrue(text.contains("Wi-Fi: down 0.0 average"))
        assertFalse(text.contains("-"  + "9"))
    }

    @Test
    fun holdsNothingThatIdentifiesServerOrUser() {
        val s = DemoSettings(
            serverAddress = "vpn.example.org", authKey = "secret-key", socksUser = "someone", socksPass = "hidden", excludedApps = "com.bank",
            dnsServers = "192.0.2.53", wgDevices = "tablet|priv|pub",
        )
        val log = MeasurementLog()
        log.add(0, up, listOf(path(1, "my-net", 0)), emptyList(), cpu(0, 0))
        log.add(1_000, up, listOf(path(1, "my-net", 5)), emptyList(), cpu(0, 0))
        val text = log.report(MeasurementLog.settingsLines(s))
        for (x in listOf("example", "secret", "someone", "hidden", "bank", "192.0", "203.0", "10.0.0", "tablet", "priv,", "my-net")) {
            assertFalse(x, text.contains(x))
        }
        assertTrue(text.contains("1.0,Other,Active"))
    }
}
