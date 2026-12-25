// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import com.wireguard.crypto.KeyPair
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneConfigTest {
    private val device = KeyPair()
    private val phone = KeyPair()

    /** Same text as WgKeys.deviceConfig in the phone app. */
    private fun text(endpoint: String = "192.0.2.1:51820", address: String = "10.66.66.2/32, 2001:db8:66:66::2/128") = """
        [Interface]
        PrivateKey = ${device.privateKey.toBase64()}
        Address = $address
        DNS = 192.0.2.53, 2001:db8::53
        MTU = 1280

        [Peer]
        PublicKey = ${phone.publicKey.toBase64()}
        Endpoint = $endpoint
        AllowedIPs = 0.0.0.0/0, ::/0
        PersistentKeepalive = 25
    """.trimIndent()

    @Test fun `probe reaches only the phone and only from our app`() {
        val c = PhoneConfig.parse(text()).probe("198.51.100.7", "own.app")
        val p = c.peers.single()
        assertEquals("198.51.100.7:51820", p.endpoint.get().toString())
        assertEquals(listOf("10.66.66.1/32"), p.allowedIps.map { it.toString() })
        assertEquals(phone.publicKey, p.publicKey)
        assertFalse(p.persistentKeepalive.isPresent)
        assertEquals(setOf("own.app"), c.`interface`.includedApplications)
        assertTrue(c.`interface`.dnsServers.isEmpty())
        assertEquals(device.privateKey, c.`interface`.keyPair.privateKey)
        assertEquals(2, c.`interface`.addresses.size)
    }

    @Test fun `full config keeps everything but endpoint address and keepalive`() {
        val c = PhoneConfig.parse(text()).full("198.51.100.7")
        val p = c.peers.single()
        assertEquals("198.51.100.7:51820", p.endpoint.get().toString())
        assertEquals(listOf("0.0.0.0/0", "::/0"), p.allowedIps.map { "${it.address.hostAddress}/${it.mask}".replace("0:0:0:0:0:0:0:0", "::") })
        assertFalse(p.persistentKeepalive.isPresent)
        assertEquals(2, c.`interface`.dnsServers.size)
        assertEquals(1280, c.`interface`.mtu.get())
        assertTrue(c.`interface`.includedApplications.isEmpty())
    }

    @Test fun `phone shows a placeholder while its hotspot is off`() {
        val c = PhoneConfig.parse(text(endpoint = "PHONE-IP:40000")).full("198.51.100.7")
        assertEquals("198.51.100.7:40000", c.peers.single().endpoint.get().toString())
    }

    @Test fun `foreign or broken text is refused without showing it`() {
        assertThrows(IllegalArgumentException::class.java) { PhoneConfig.parse(text(address = "10.0.0.2/32")) }
        for (bad in listOf("", "hello", "https://example.com", text().replace("PrivateKey = ", "PrivateKey = x"), text().substringBefore("[Peer]"))) {
            val e = assertThrows(IllegalArgumentException::class.java) { PhoneConfig.parse(bad) }
            assertFalse(e.message!!.contains(device.privateKey.toBase64()))
        }
    }

    @Test fun `gateway is the IPv4 default route's`() {
        fun a(s: String) = InetAddress.getByName(s)
        assertEquals("192.0.2.1", defaultGateway(listOf(24 to a("0.0.0.0"), 0 to a("fe80::1"), 0 to a("192.0.2.1"))))
        assertNull(defaultGateway(listOf(24 to a("192.0.2.1"), 0 to a("0.0.0.0"), 0 to a("fe80::1"), 0 to null)))
        assertNull(defaultGateway(emptyList()))
    }
}
