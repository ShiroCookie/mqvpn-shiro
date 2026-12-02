// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.data.ApplyKind
import com.mqvpn.app.data.applyKind
import com.mqvpn.sdk.core.model.MqvpnConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplyKindTest {
    private val base = MqvpnConfig(serverAddress = "vpn.example.org", serverPort = 8443, authKey = "k")

    @Test
    fun `no session or same config needs nothing`() {
        assertEquals(ApplyKind.NONE, applyKind(null, base))
        assertEquals(ApplyKind.NONE, applyKind(base, base.copy()))
    }

    @Test
    fun `proxy-only changes restart just the proxy`() {
        assertEquals(ApplyKind.PROXY, applyKind(base, base.copy(socksPort = 1080, socksUser = "tab", socksPass = "x")))
        assertEquals(ApplyKind.PROXY, applyKind(base.copy(socksPort = 1080), base.copy(socksPort = 1080, socksBlockQuic = true)))
    }

    @Test
    fun `anything else reconnects`() {
        assertEquals(ApplyKind.RECONNECT, applyKind(base, base.copy(wifiPathEnabled = false)))
        assertEquals(ApplyKind.RECONNECT, applyKind(base, base.copy(pathHealth = true, socksPort = 1080)))
    }
}
