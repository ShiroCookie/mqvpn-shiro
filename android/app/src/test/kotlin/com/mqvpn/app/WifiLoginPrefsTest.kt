// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.service.WifiLoginPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiLoginPrefsTest {
    @Test
    fun approvableDropsLoginPrefixes() {
        assertEquals("wifionice.de", WifiLoginPrefs.approvable("login.wifionice.de"))
        assertEquals("hotsplots.de", WifiLoginPrefs.approvable("www.hotsplots.de."))
        assertEquals("portal.de", WifiLoginPrefs.approvable("portal.de"))
        assertEquals("guest.hotel-example.com", WifiLoginPrefs.approvable("guest.hotel-example.com"))
    }

    @Test
    fun matchesWholeDomainOnly() {
        val hosts = WifiLoginPrefs.DEFAULT_HOSTS
        assertTrue(WifiLoginPrefs.matches(hosts, "login.wifionice.de"))
        assertTrue(WifiLoginPrefs.matches(hosts, "WIFIONICE.DE"))
        assertTrue(WifiLoginPrefs.matches(hosts, "rewe-wlan.conn4.com"))
        assertFalse(WifiLoginPrefs.matches(hosts, "other-hotel.conn4.com"))
        assertFalse(WifiLoginPrefs.matches(hosts, "evilwifionice.de"))
        assertFalse(WifiLoginPrefs.matches(hosts, "wifionice.de.evil.com"))
    }
}
