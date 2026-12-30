// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.wg.GatewayState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayStateTest {
    @Test
    fun aStopWhileStartingStopsItAndTheLateAnswerDoesNotReviveIt() {
        val g = GatewayState<List<String>>()
        val want = listOf("a")
        assertTrue(g.begin(want))
        assertTrue("still starting, but must be stopped", g.stop())
        g.started(want, 1)
        assertEquals(0, g.devices)
        assertFalse(g.stop())
        assertTrue("a later connect starts it again", g.begin(want))
    }

    @Test
    fun theSameGatewaySurvivesAReconnectAndAFailedStartIsRetried() {
        val g = GatewayState<List<String>>()
        val want = listOf("a")
        g.begin(want)
        g.started(want, 1)
        assertFalse(g.begin(listOf("a")))
        assertEquals(1, g.devices)
        val other = listOf("b")
        assertTrue(g.begin(other))
        g.started(other, 0)
        assertTrue(g.begin(listOf("b")))
    }
}
