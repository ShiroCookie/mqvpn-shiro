// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import com.mqvpn.sdk.core.model.PathInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InterruptionLogTest {
    private fun p(iface: String, status: Int = 1) = PathInfo(1, status, iface, 0, 0, 10)
    private val both = listOf(p("wifi-1"), p("cellular-2"))

    @Test
    fun aLostLineIsNotedAndClosedByAnotherNetworkOfItsKind() {
        val l = InterruptionLog()
        l.onPaths(both, 1_000)
        l.onPaths(listOf(p("wifi-1", status = 4), p("cellular-2")), 5_000)
        assertEquals(listOf(Interruption(5_000, null, "Wi-Fi")), l.items())
        l.onPaths(listOf(p("wifi-7"), p("cellular-2")), 9_000)
        assertEquals(listOf(Interruption(5_000, 9_000, "Wi-Fi")), l.items())
    }

    @Test
    fun aRestingLineIsNotAway() {
        val l = InterruptionLog()
        l.onPaths(both, 1_000)
        l.onPaths(listOf(p("wifi-1"), p("cellular-2", status = 3)), 2_000)
        assertTrue(l.items().isEmpty())
    }

    @Test
    fun aTunnelOutageIsOneEntryAndLinesComingUpSlowlyAreNotNoted() {
        val l = InterruptionLog()
        l.onPaths(both, 1_000)
        l.onTunnelLost(10_000)
        l.onTunnelLost(11_000) // reconnecting -> connecting
        l.onTunnelBack(14_000)
        l.onPaths(listOf(p("cellular-3")), 14_500)
        l.onPaths(listOf(p("cellular-3"), p("wifi-4")), 16_000)
        val both = setOf("Wi-Fi", "Cellular")
        assertEquals(listOf(Interruption(10_000, 14_000, null, both, both)), l.items())
    }

    @Test
    fun aLineThatDoesNotReturnWithTheTunnelIsAwaySinceTheOutage() {
        val l = InterruptionLog()
        l.onPaths(both, 1_000)
        l.onTunnelLost(10_000)
        l.onTunnelBack(14_000)
        l.onPaths(listOf(p("cellular-3")), 14_500)
        l.onPaths(listOf(p("cellular-3")), 19_500)
        assertEquals(Interruption(10_000, null, "Wi-Fi"), l.items()[0])
        assertEquals(setOf("Cellular"), l.items()[1].after)
    }

    @Test
    fun onlyTheNewestAreKept() {
        val l = InterruptionLog(max = 3)
        repeat(5) { l.onTunnelLost(it * 100L); l.onTunnelBack(it * 100L + 50) }
        assertEquals(listOf(400L, 300L, 200L), l.items().map { it.startMs })
    }
}
