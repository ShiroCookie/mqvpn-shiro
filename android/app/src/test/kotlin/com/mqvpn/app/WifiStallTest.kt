// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.service.WifiStall
import com.mqvpn.sdk.core.model.PathInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WifiStallTest {
    private val none = emptySet<String>()
    private fun p(status: Int, tx: Long, rx: Long, iface: String = "wifi-1") = PathInfo(1, status, iface, tx, rx, 10)

    @Test fun answeredTrafficAndIdleAreFine() {
        val s = WifiStall()
        assertEquals(none, s.feed(listOf(p(1, 0, 0)), 0))
        assertEquals(none, s.feed(listOf(p(1, 100, 0)), 1_000)) // just sent
        assertEquals(none, s.feed(listOf(p(1, 200, 90)), 2_000)) // answered
        assertNull(s.doubtSince)
        assertEquals(none, s.feed(listOf(p(1, 200, 90)), 600_000)) // a quiet night
        assertNull(s.doubtSince)
    }

    @Test fun sentWithoutAnswerStallsAndRecovers() {
        val s = WifiStall()
        s.feed(listOf(p(1, 0, 0)), 0)
        s.feed(listOf(p(1, 100, 0)), 1_000)
        assertNotNull(s.doubtSince)
        assertEquals(none, s.feed(listOf(p(1, 200, 0)), 8_000))
        assertEquals(setOf("wifi-1"), s.feed(listOf(p(1, 200, 0)), 9_000)) // nothing new to report: still seen
        assertEquals(none, s.feed(listOf(p(1, 300, 50)), 10_000))
        assertNull(s.doubtSince)
    }

    @Test fun unusablePathStallsEvenWithoutTraffic() {
        for (status in listOf(0, 2, 4)) {
            val s = WifiStall()
            assertEquals(none, s.feed(listOf(p(status, 0, 0)), 0))
            assertEquals(setOf("wifi-1"), s.feed(listOf(p(status, 0, 0)), 8_000))
        }
        // a backup path rests on purpose
        val s = WifiStall()
        s.feed(listOf(p(3, 0, 0)), 0)
        assertEquals(none, s.feed(listOf(p(3, 0, 0)), 60_000))
    }

    @Test fun onlyWifiCountsAndAGonePathIsForgotten() {
        val s = WifiStall()
        s.feed(listOf(p(4, 0, 0, "cellular-2"), p(0, 0, 0)), 0)
        assertEquals(setOf("wifi-1"), s.feed(listOf(p(4, 0, 0, "cellular-2"), p(0, 0, 0)), 9_000))
        s.feed(listOf(p(4, 0, 0, "cellular-2")), 10_000)
        assertNull(s.doubtSince)
        assertEquals(none, s.feed(listOf(p(0, 0, 0)), 11_000))
    }
}
