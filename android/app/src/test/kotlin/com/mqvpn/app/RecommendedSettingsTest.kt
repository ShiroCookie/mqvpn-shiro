// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.SplitChoice
import com.mqvpn.app.data.isRecommended
import com.mqvpn.app.data.recommended
import com.mqvpn.app.data.splitChoice
import com.mqvpn.sdk.core.model.MqvpnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendedSettingsTest {
    private val mine = DemoSettings(
        serverAddress = "vpn.example.org", serverPort = 8443, authKey = "k", killSwitch = true,
        dnsServers = "192.168.1.1", pathCellular = true, pathWifi = true,
        socksEnabled = true, socksUser = "tab", socksPass = "secret",
    ).let { it.copy(scheduler = DemoSettings.SchedulerChoice.WLB.name, nativeEngineLoop = true) }

    @Test
    fun `recommended sets the measured best and keeps personal settings`() {
        val r = mine.recommended()
        assertEquals(SplitChoice.LOW_LATENCY, r.splitChoice())
        assertTrue(r.hybridEnabled && r.reorderEnabled && r.nativeTunPath && r.pathHealth && r.socksBlockQuic && r.idleSleep && r.smallUdpCopies)
        assertFalse(r.nativeEngineLoop || r.engineHighPriority || r.ackOnFastestPath)
        assertEquals("vpn.example.org", r.serverAddress)
        assertEquals(8443, r.serverPort)
        assertTrue(r.killSwitch)
        assertEquals("192.168.1.1", r.dnsServers)
        assertEquals("tab", r.socksUser)
        // the server is asked to schedule the download the same way
        assertTrue(r.toMqvpnConfig().requestServerScheduler)
        assertEquals(MqvpnConfig.Scheduler.MIN_RTT, r.toMqvpnConfig().scheduler)
    }

    @Test
    fun `isRecommended after applying, not before`() {
        assertFalse(mine.isRecommended())
        assertTrue(mine.recommended().isRecommended())
    }
}
