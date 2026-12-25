// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import org.junit.Assert.assertEquals
import org.junit.Test

class RatesTest {
    @Test fun `speed, peak and window`() {
        val r = Rates()
        r.add(1, 5_000, 0, 1_000) // first look: no speed yet
        assertEquals(0, r.samples.size)
        r.add(1, 130_000, 12_500, 2_000)
        assertEquals(Rate(2_000, 1_000_000, 100_000), r.samples.last())
        r.add(1, 130_000, 12_500, 3_000)
        assertEquals(0, r.samples.last().down)
        assertEquals(1_000_000, r.peakDown)
        for (t in 4..100L) r.add(1, 130_000, 12_500, t * 1000)
        assertEquals(40_000, r.samples.first().atMs)
    }

    @Test fun `a pause gives no speed, a new tunnel starts over`() {
        val r = Rates()
        r.add(1, 0, 0, 1_000)
        r.add(1, 1_000, 0, 2_000)
        r.add(1, 9_000_000, 0, 30_000)
        assertEquals(1, r.samples.size)
        r.add(2, 500, 0, 31_000)
        assertEquals(0, r.samples.size)
        assertEquals(0, r.peakDown)
        r.add(2, 625, 0, 32_000)
        assertEquals(1_000, r.samples.single().down)
    }

    @Test fun formats() {
        assertEquals("0 bps", formatBps(0))
        assertEquals("12.5 Mbps", formatBps(12_500_000))
        assertEquals("1.5 GB", formatBytes(1_500_000_000))
        assertEquals(20_000_000, ceilNice(12_500_000))
        assertEquals(10_000, ceilNice(0))
        assertEquals("2 min ago", formatAge(130))
    }
}
