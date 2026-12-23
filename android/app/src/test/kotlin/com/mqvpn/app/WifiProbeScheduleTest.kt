// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.service.WifiLoginWatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiProbeScheduleTest {
    private fun times(accepted: Boolean): List<Long> {
        var t = 0L
        return generateSequence(0) { it + 1 }
            .map { WifiLoginWatcher.probeDelayS(it, accepted) }
            .takeWhile { it != null }
            .map { t += it!!; t }
            .toList()
    }

    @Test
    fun acceptedWifiIsCheckedFourTimes() {
        assertEquals(listOf(1L, 4L, 12L, 30L), times(accepted = true))
    }

    @Test
    fun wifiNobodyAcceptsIsAskedLongerButNotForever() {
        val t = times(accepted = false)
        assertEquals(listOf(1L, 4L, 12L, 30L, 90L), t.take(5))
        assertEquals(630L, t.last())
        assertNull(WifiLoginWatcher.probeDelayS(t.size, false))
    }
}
