// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.data.ApplyKind
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.applyKind
import com.mqvpn.app.wg.WgKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WgSettingsTest {
    private val base = DemoSettings(serverAddress = "vpn.example.org", authKey = "k")

    @Test
    fun devicesRoundTripAndReachTheConfigOnlyWhenEnabled() {
        val s = base.copy(wgKey = "K", wgPub = "P").withWgDevices(
            listOf(DemoSettings.WgDevice("Tab|let", "priv1", "pub1"), DemoSettings.WgDevice("Laptop", "priv2", "pub2")),
        )
        assertEquals(listOf("Tab let", "Laptop"), s.wgDeviceList().map { it.name })
        assertEquals(0, s.toMqvpnConfig().wgPort)
        val on = s.copy(wgEnabled = true).toMqvpnConfig()
        assertEquals(51820, on.wgPort)
        assertEquals(listOf("pub1", "pub2"), on.wgPeers)
        assertEquals("K", on.wgPrivateKey)
    }

    @Test
    fun removingADeviceKeepsTheAddressesOfTheOthers() {
        fun dev(n: String) = DemoSettings.WgDevice(n, "priv$n", "pub$n")
        val s = base.copy(wgKey = "K", wgPub = "P", wgEnabled = true).withWgDevices(listOf(dev("A"), dev("B"), dev("C")))
        val without = s.withoutWgDevice(0, "nobody")
        // the position in this list is the device's address
        assertEquals(listOf("nobody", "pubB", "pubC"), without.toMqvpnConfig().wgPeers)
        assertEquals(listOf("B", "C"), without.wgDeviceList().map { it.name })
        // a new device takes the free address
        assertEquals(listOf("pubD", "pubB", "pubC"), without.withWgDevice(dev("D")).toMqvpnConfig().wgPeers)
        // nothing is left behind at the end
        assertEquals("", without.withoutWgDevice(1, "x").withoutWgDevice(2, "y").wgDevices)
        assertEquals(0, without.withoutWgDevice(1, "x").withoutWgDevice(2, "y").toMqvpnConfig().wgPort)
    }

    @Test
    fun gatewayChangesApplyWithoutReconnect() {
        val a = base.toMqvpnConfig()
        val b = base.copy(wgEnabled = true, wgKey = "K", wgPub = "P")
            .withWgDevices(listOf(DemoSettings.WgDevice("T", "x", "y"))).toMqvpnConfig()
        assertEquals(ApplyKind.PROXY, applyKind(a, b))
    }

    @Test
    fun deviceConfigLooksLikeWgQuick() {
        val c = WgKeys.deviceConfig(0, "PRIV", "PUB", "192.168.43.1", 51820, listOf("1.1.1.1", "2606:4700:4700::1111"))
        assertTrue(c.contains("Address = 10.66.66.2/32"))
        assertTrue(c.contains("Endpoint = 192.168.43.1:51820"))
        assertTrue(c.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
        assertTrue(c.contains("Address = 10.66.66.2/32, 2001:db8:66:66::2/128"))
        assertTrue(c.contains("DNS = 1.1.1.1, 2606:4700:4700::1111\n"))
        assertTrue(c.contains("MTU = 1280"))
    }
}
