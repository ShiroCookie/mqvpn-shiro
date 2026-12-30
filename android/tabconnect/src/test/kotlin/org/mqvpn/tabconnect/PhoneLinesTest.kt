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
        val first = c.add(PhoneLines.parse(text(1000, 1000))!!.lines, 10_000)
        assertEquals(listOf("Wi-Fi", "Cellular"), first.map { it.line.name })
        assertEquals(listOf<Int?>(null, null), first.map { it.share })
        val r = c.add(PhoneLines.parse(text(751_000, 251_000))!!.lines, 12_000)
        assertEquals(listOf(3_000_000L, 1_000_000L), r.map { it.down })
        assertEquals(listOf<Int?>(75, 25), r.map { it.share })
        assertEquals("↓ 3.0 Mbps   ↑ 0 bps   75 %   20 ms", PhoneLines.describe(r[0]))
    }

    @Test
    fun aLineThatCameBackOrAPauseIsNoSpeed() {
        val c = PhoneLines()
        c.add(PhoneLines.parse(text(5_000_000, 0))!!.lines, 1000)
        assertEquals(0L, c.add(PhoneLines.parse(text(100, 0))!!.lines, 3000)[0].down)
        assertEquals(0L, c.add(PhoneLines.parse(text(9_000_000, 0))!!.lines, 60_000)[0].down)
    }

    @Test
    fun otherAnswersAndClosedLines() {
        assertNull(PhoneLines.parse("hello"))
        assertEquals(PhoneAnswer(emptyList(), emptyList()), PhoneLines.parse("mqs1\n"))
        assertEquals(1, PhoneLines.parse("mqs1\nbroken x\nwifi-1 1 2 3 4\n")!!.lines.size)
        assertEquals(emptyList<LineRate>(), PhoneLines().add(PhoneLines.parse("mqs1\nwifi-1 4 2 3 4\n")!!.lines, 1))
        assertEquals("connecting", PhoneLines.describe(LineRate(PhoneLine("wifi-1", 0, 0, 0, 0), 0, 0, null)))
    }

    @Test
    fun sessionTotalsKeepLinesThatAreGone() {
        val a = PhoneLines.parse("mqs1\ncellular-7 1 10 0 45\nsession wifi 700000 50000 later\nsession cellular 200000 50000\nsession x\n")!!
        assertEquals(1, a.lines.size)
        assertEquals(listOf("Wi-Fi", "Cellular"), a.session.map { it.name })
        assertEquals("↓ 700.0 KB   ↑ 50.0 KB   75 %", PhoneLines.describe(a.session[0], a.session))
    }
}
