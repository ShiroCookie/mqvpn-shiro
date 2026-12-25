// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneLinesTest {
    private fun text(wifi: Long, mobile: Long) = "mqs1\nwifi-12 1 $wifi 0 20\ncellular-7 1 $mobile 0 45 later\n"

    @Test
    fun speedsAndShares() {
        val c = PhoneLines()
        val first = c.add(PhoneLines.parse(text(1000, 1000))!!, 10_000)
        assertEquals(listOf("Wi-Fi", "Mobile"), first.map { it.line.name })
        assertEquals(listOf<Int?>(null, null), first.map { it.share })
        val r = c.add(PhoneLines.parse(text(751_000, 251_000))!!, 12_000)
        assertEquals(listOf(3_000_000L, 1_000_000L), r.map { it.down })
        assertEquals(listOf<Int?>(75, 25), r.map { it.share })
        assertEquals("↓ 3.0 Mbps   ↑ 0 bps   75 %   20 ms", PhoneLines.describe(r[0]))
    }

    @Test
    fun aLineThatCameBackOrAPauseIsNoSpeed() {
        val c = PhoneLines()
        c.add(PhoneLines.parse(text(5_000_000, 0))!!, 1000)
        assertEquals(0L, c.add(PhoneLines.parse(text(100, 0))!!, 3000)[0].down)
        assertEquals(0L, c.add(PhoneLines.parse(text(9_000_000, 0))!!, 60_000)[0].down)
    }

    @Test
    fun otherAnswersAndClosedLines() {
        assertNull(PhoneLines.parse("hello"))
        assertEquals(emptyList<PhoneLine>(), PhoneLines.parse("mqs1\n"))
        assertEquals(1, PhoneLines.parse("mqs1\nbroken x\nwifi-1 1 2 3 4\n")!!.size)
        assertEquals(emptyList<LineRate>(), PhoneLines().add(PhoneLines.parse("mqs1\nwifi-1 4 2 3 4\n")!!, 1))
        assertEquals("connecting", PhoneLines.describe(LineRate(PhoneLine("wifi-1", 0, 0, 0, 0), 0, 0, null)))
    }
}
