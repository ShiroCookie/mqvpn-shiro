// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabproxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyConfigTest {
    @Test
    fun `url with and without login`() {
        assertEquals("socks5://192.168.43.1:1080", ProxyConfig().proxyUrl("192.168.43.1"))
        assertEquals("socks5://tab:p%40ss%20w@10.0.0.1:1081",
            ProxyConfig(port = 1081, user = "tab", pass = "p@ss w").proxyUrl("10.0.0.1"))
    }

    @Test
    fun `cli args are shlex-safe`() {
        val a = ProxyConfig(user = "a'b", pass = "x").cliArgs(42, "10.0.0.1")
        assertTrue(a, a.startsWith("tun2proxy --tun-fd 42 --close-fd-on-drop true --proxy "))
        assertTrue(a, a.contains("--dns over-tcp --dns-addr 1.1.1.1"))
        assertEquals("'a b'", ProxyConfig.quote("a b"))
        assertEquals("'it'\\''s'", ProxyConfig.quote("it's"))
    }

    @Test
    fun `validation`() {
        assertTrue(ProxyConfig().problems().isEmpty())
        assertEquals(1, ProxyConfig(port = 0).problems().size)
        assertEquals(1, ProxyConfig(user = "x").problems().size)
        assertEquals(1, ProxyConfig(dns = "dns.google").problems().size)
        assertEquals(1, ProxyConfig(host = "999.1.1.1").problems().size)
    }
}
