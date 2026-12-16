// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.data.DemoSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class ExcludedAppsTest {
    @Test
    fun toggleKeepsASortedSetAndReachesTheConfig() {
        var s = DemoSettings()
        s = s.withExcludedApp("com.google.android.projection.gearhead", true)
            .withExcludedApp("com.example.bank", true)
            .withExcludedApp("com.example.bank", true)
        assertEquals("com.example.bank,com.google.android.projection.gearhead", s.excludedApps)
        s = s.withExcludedApp("com.example.bank", false)
        assertEquals(setOf("com.google.android.projection.gearhead"), s.excludedAppSet())
        assertEquals(listOf("com.google.android.projection.gearhead"), s.toMqvpnConfig().excludedApps)
    }

    @Test
    fun wifiLoginBypassIsOnByDefaultAndReachesTheConfig() {
        assertEquals(true, DemoSettings().toMqvpnConfig().wifiLoginBypass)
        assertEquals(false, DemoSettings(wifiLoginBypass = false).toMqvpnConfig().wifiLoginBypass)
    }
}
