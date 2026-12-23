// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.isIpLiteral
import com.mqvpn.sdk.core.model.MqvpnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsMtuSettingsTest {
    private val base = DemoSettings(serverAddress = "vpn.example.de", serverPort = 8443, authKey = "k")

    @Test
    fun `ip literals`() {
        for (ok in listOf("192.168.178.1", "1.1.1.1", "::1", "2606:4700:4700::1111", "fe80::1", "::ffff:10.0.0.1", "1:2:3:4:5:6:7:8"))
            assertTrue(ok, isIpLiteral(ok))
        for (bad in listOf("256.1.1.1", "1.1.1", "router.local", "1:2:3:4:5:6:7:8:9", "1::2::3", "gggg::1", "01.2.3.4", ""))
            assertFalse(bad, isIpLiteral(bad))
    }

    @Test
    fun `empty dns uses the default`() {
        assertEquals(MqvpnConfig.DEFAULT_DNS, base.toMqvpnConfig().dnsServers)
    }

    @Test
    fun `custom dns list`() {
        val s = base.copy(dnsServers = "192.168.178.1, 2606:4700:4700::1111 192.168.178.1")
        assertTrue(s.dnsServersValid())
        assertEquals(listOf("192.168.178.1", "2606:4700:4700::1111"), s.toMqvpnConfig().dnsServers)
    }

    @Test
    fun `host names are refused`() {
        val s = base.copy(dnsServers = "dns.google")
        assertFalse(s.dnsServersValid())
        assertFalse(s.isValid())
    }

    @Test
    fun `mtu goes to the config`() {
        assertEquals(0, base.toMqvpnConfig().pathMtu)
        assertEquals(1280, base.copy(pathMtu = 1280).toMqvpnConfig().pathMtu)
        assertFalse(base.copy(pathMtu = 1000).pathMtuValid())
    }
}

class ExcludedRoutesTest {
    private val base = DemoSettings(serverAddress = "vpn.example.de", serverPort = 8443, authKey = "k")

    @Test
    fun `preset and bare ips`() {
        val s = base.copy(excludedRoutes = DemoSettings.HOTSPOT_PRESET + ", 192.168.44.1 fd00::/8")
        assertTrue(s.excludedRoutesValid())
        assertEquals(
            listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.44.1/32", "fd00::/8"),
            s.toMqvpnConfig().excludedRoutes,
        )
    }

    @Test
    fun `invalid entries`() {
        for (bad in listOf("10.0.0.0/33", "10.0.0.0/0", "hotspot", "10.0.0/8")) {
            assertFalse(bad, base.copy(excludedRoutes = bad).excludedRoutesValid())
        }
        assertTrue(base.copy(excludedRoutes = "").excludedRoutesValid())
        assertEquals(emptyList<String>(), base.toMqvpnConfig().excludedRoutes)
    }
}
