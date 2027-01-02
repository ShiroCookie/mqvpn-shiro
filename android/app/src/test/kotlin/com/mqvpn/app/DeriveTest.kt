// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import com.mqvpn.app.ui.BandwidthSample
import com.mqvpn.app.ui.BannerView
import com.mqvpn.app.ui.Tone
import com.mqvpn.app.ui.failoverBanner
import com.mqvpn.app.ui.fmtElapsed
import com.mqvpn.app.ui.fmtMbps
import com.mqvpn.app.ui.pathCardViews
import com.mqvpn.app.ui.statusView
import com.mqvpn.sdk.core.model.ServerLookup
import com.mqvpn.app.ui.connectingLine
import com.mqvpn.app.ui.serverIpSuffix
import com.mqvpn.sdk.core.model.MqvpnError
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.ReconnectInfo
import com.mqvpn.sdk.core.model.TunnelInfo
import com.mqvpn.sdk.network.PathType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeriveTest {
    private val tunnel = TunnelInfo(
        assignedIp = "10.0.0.2", prefix = 24, serverIp = "10.0.0.1", serverPrefix = 24, mtu = 1280,
    )

    @Test fun connected() {
        val v = statusView(MqvpnState.Connected(tunnel), "00:12:41")
        assertEquals("Connected", v.title)
        assertEquals("Protected · 00:12:41", v.sub)
        assertEquals(Tone.OK, v.tone)
        assertFalse(v.pulsing)
    }

    @Test fun disconnected() {
        val v = statusView(MqvpnState.Disconnected, null)
        assertEquals("Not Connected", v.title)
        assertEquals("Tap the button to connect and protect your traffic", v.sub)
        assertFalse(v.pulsing)
    }

    @Test fun connectingAndReconnectingPulse() {
        for (s in listOf(MqvpnState.Connecting, MqvpnState.Reconnecting(ReconnectInfo(3)))) {
            val v = statusView(s, null)
            assertEquals(if (s is MqvpnState.Reconnecting) "Reconnecting…" else "Connecting…", v.title)
            assertEquals("Contacting server…", v.sub)
            assertTrue(v.pulsing)
        }
    }

    @Test fun connectingLineShowsTheResolvedAddress() {
        val h = "vpn.example.org"
        assertEquals("Contacting server…", connectingLine(h, ServerLookup()))
        assertEquals("Contacting $h\n203.0.113.5", connectingLine(h, ServerLookup("203.0.113.5")))
        assertEquals("Contacting 203.0.113.5…", connectingLine("203.0.113.5", ServerLookup("203.0.113.5")))
        assertTrue(connectingLine(h, ServerLookup(failed = true)).startsWith("Can't find $h"))
        assertEquals(" (203.0.113.5)", serverIpSuffix(h, ServerLookup("203.0.113.5")))
        assertEquals("", serverIpSuffix("203.0.113.5", ServerLookup("203.0.113.5")))
        assertEquals("", serverIpSuffix(h, ServerLookup()))
    }

    @Test fun eachPathShowsTheAddressItReallyUses() {
        val h = "vpn.example.org"
        val v4 = ServerLookup("203.0.113.5")
        val wifi = path("wifi-1").copy(serverIp = "203.0.113.5")
        val cell = path("cellular-2").copy(serverIp = "2001:db8::5")
        assertEquals(" (2001:db8::5)", serverIpSuffix(h, v4, listOf(cell)))
        assertEquals(" (203.0.113.5, 2001:db8::5)", serverIpSuffix(h, v4, listOf(wifi, cell)))
        assertEquals("Contacting $h\n2001:db8::5", connectingLine(h, v4, listOf(cell)))
        assertEquals(" (203.0.113.5)", serverIpSuffix(h, v4, listOf(wifi, cell.copy(status = 4))))
        val cards = pathCardViews(listOf(wifi, cell), setOf(PathType.WIFI, PathType.CELLULAR), null)
        assertEquals("2001:db8::5", cards.first { it.type == PathType.CELLULAR }.serverIp)
    }

    @Test fun errorShowsMessage() {
        val v = statusView(MqvpnState.Error(MqvpnError.AuthFailed("PSK authentication failed")), null)
        assertEquals("Not Connected", v.title)
        assertEquals("PSK authentication failed", v.sub)
        assertEquals(Tone.WARN, v.tone)
    }

    private fun path(iface: String, status: Int = 1) = PathInfo(1, status, iface, 0, 0, 10)

    @Test fun pathCardsFixedOrderDimAndBar() {
        val sample = BandwidthSample(
            0, 0, 0,
            mapOf("wifi-1" to 40_000_000L, "cellular-2" to 10_000_000L),
            mapOf("wifi-1" to 5_000_000L),
        )
        val v = pathCardViews(
            listOf(path("wifi-1"), path("cellular-2", 3)),
            setOf(PathType.WIFI, PathType.CELLULAR), sample,
        )
        assertEquals(listOf(PathType.WIFI, PathType.CELLULAR, PathType.ETHERNET, PathType.BLUETOOTH), v.map { it.type })
        assertEquals(listOf("Wi-Fi", "Cellular", "Ethernet", "Bluetooth"), v.map { it.name })
        assertEquals(listOf(true, true, false, false), v.map { it.available })
        assertEquals(listOf(true, false, false, false), v.map { it.active })
        assertEquals(listOf(true, true, false, false), v.map { it.connected }) // standby backup counts
        assertEquals(40_000_000L, v[0].rateBps) // download rate, as desktop Paths.svelte shows p.rate
        assertEquals(1f, v[0].barFraction, 0f)
        assertEquals(0.25f, v[1].barFraction, 0f)
        assertEquals("Not connected to a paired device", v[3].sub)
        assertEquals("No cable", v[2].sub)
    }

    @Test fun backupPathStaysListedAfterFailover() {
        // Wi-Fi failed (degraded), the standby cellular backup carries the traffic.
        val v = pathCardViews(
            listOf(path("wifi-1", 2), path("cellular-2", 3)),
            setOf(PathType.WIFI, PathType.CELLULAR), null,
        )
        assertEquals(listOf(false, true, false, false), v.map { it.connected })
    }

    private val wifiCell = setOf(PathType.WIFI, PathType.CELLULAR)

    @Test fun lostPrimaryUnderBackupNamesTheBackupAndItsReturnClears() {
        val up = listOf(path("wifi-1"), path("cellular-2", 3))
        val down = listOf(path("cellular-2", 3)) // Android removes the lost network's path
        val b = failoverBanner(up, down, setOf(PathType.WIFI), true, null)
        assertEquals(BannerView("Wi-Fi lost — traffic continues on Cellular.", Tone.WARN), b)
        assertEquals(b, failoverBanner(down, down, setOf(PathType.WIFI), true, b)) // no change keeps it
        assertNull(failoverBanner(down, up, setOf(PathType.WIFI), true, b))
        assertNull(failoverBanner(down, emptyList(), setOf(PathType.WIFI), true, b)) // the backup went too
    }

    @Test fun backupComingAndGoingRaisesNothing() {
        val both = listOf(path("wifi-1"), path("cellular-2", 3))
        val wifiOnly = listOf(path("wifi-1"))
        assertNull(failoverBanner(both, wifiOnly, setOf(PathType.WIFI), true, null))
        assertNull(failoverBanner(wifiOnly, both, setOf(PathType.WIFI), true, null))
    }

    @Test fun mobileDataAtRestRaisesNothing() {
        val both = listOf(path("wifi-1"), path("cellular-2"))
        val resting = listOf(path("wifi-1"), path("cellular-2", 3))
        assertNull(failoverBanner(both, resting, wifiCell, false, null))
        assertNull(failoverBanner(resting, both, wifiCell, false, null))
        assertEquals(
            "Wi-Fi lost — traffic continues on Cellular.",
            failoverBanner(resting, listOf(path("cellular-2", 3)), wifiCell, false, null)?.text,
        )
    }

    @Test fun lostAndBackWhenSharing() {
        val both = listOf(path("wifi-1"), path("cellular-2"))
        val cellOnly = listOf(path("cellular-2"), path("wifi-1", 2))
        assertEquals(
            BannerView("Wi-Fi lost — traffic continues on Cellular.", Tone.WARN),
            failoverBanner(both, cellOnly, wifiCell, false, null),
        )
        assertEquals(
            BannerView("Wi-Fi is back — sharing traffic across both connections again.", Tone.OK),
            failoverBanner(cellOnly, both, wifiCell, false, null),
        )
        assertEquals(
            "Wi-Fi and Cellular are back — sharing traffic across both connections again.",
            failoverBanner(emptyList(), both, wifiCell, false, null)?.text,
        )
    }

    @Test fun noRemainingPathClearsAndAFreshConnectRaisesNothing() {
        val both = listOf(path("wifi-1"), path("cellular-2"))
        val old = BannerView("x", Tone.WARN)
        assertNull(failoverBanner(both, emptyList(), wifiCell, false, old))
        assertNull(failoverBanner(listOf(path("wifi-1", 0), path("cellular-2", 0)), both, emptySet(), false, null))
    }

    @Test fun noSampleMeansZeroBars() {
        val v = pathCardViews(emptyList(), setOf(PathType.WIFI), null)
        assertTrue(v.all { it.rateBps == 0L && it.barFraction == 0f })
    }

    @Test fun formats() {
        assertEquals("46.3", fmtMbps(46_300_000))
        assertEquals("123", fmtMbps(123_400_000))
        assertEquals("12:41", fmtElapsed(761))
        assertEquals("1:00:00", fmtElapsed(3600))
        assertEquals("00:45", fmtElapsed(45))
    }
}
