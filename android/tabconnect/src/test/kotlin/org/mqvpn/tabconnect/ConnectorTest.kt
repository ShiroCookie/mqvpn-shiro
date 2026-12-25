// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorTest {
    private val c = Connector()
    private val hotspot = "192.0.2.1"
    private val down = listOf(Action.CancelRetry, Action.Down)

    private fun assertProbe(actual: List<Action>, gw: String = hotspot, takeOver: Boolean = false) {
        assertEquals(listOf(Action.CancelRetry, Action.StartProbe(c.attempt, gw, takeOver)), actual)
        assertEquals(gw, c.gateway)
        assertEquals(Phase.SEARCHING, c.phase)
    }

    private fun probed(r: Probe) = c.on(Event.Probed(c.attempt, r))

    private fun connect() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        probed(Probe.PHONE)
        c.on(Event.FullUp(c.attempt, true))
        assertEquals(Phase.CONNECTED, c.phase)
    }

    /** Lets a whole ladder of tries fail; returns the waits. */
    private fun failAll(): List<Long> {
        val waits = ArrayList<Long>()
        while (true) {
            val retry = probed(Probe.NOBODY).filterIsInstance<Action.RetryIn>().singleOrNull() ?: return waits
            assertEquals(Phase.WAITING, c.phase)
            waits += retry.ms
            assertProbe(c.on(Event.RetryDue))
        }
    }

    @Test fun `probe first, full tunnel only after the handshake`() {
        assertEquals(down, c.on(Event.Auto(true)))
        assertEquals(Phase.NO_NETWORK, c.phase)
        assertProbe(c.on(Event.Network(1, hotspot)))
        assertEquals(listOf(Action.StartFull(c.attempt, hotspot)), probed(Probe.PHONE))
        assertEquals(Phase.SEARCHING, c.phase)
        c.on(Event.FullUp(c.attempt, true))
        assertEquals(Phase.CONNECTED, c.phase)
    }

    @Test fun `foreign network - growing waits, then quiet`() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        assertEquals(Connector.RETRY_MS, failAll())
        assertEquals(Phase.NOT_FOUND, c.phase)
        assertFalse(c.finished)
        // the same link properties again change nothing
        assertEquals(emptyList<Action>(), c.on(Event.Network(1, hotspot)))
        // screen on: one look, no new ladder
        assertProbe(c.on(Event.Wake(opened = false)))
        assertEquals(down, probed(Probe.NOBODY))
        assertEquals(Phase.NOT_FOUND, c.phase)
        // app opened, or another network: everything again
        c.on(Event.Wake(opened = true))
        assertEquals(Connector.RETRY_MS, failAll())
        c.on(Event.Network(2, hotspot))
        assertEquals(Phase.SEARCHING, c.phase)
    }

    @Test fun `screen on while waiting looks at once and keeps the ladder position`() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        assertTrue(Action.RetryIn(Connector.RETRY_MS[0]) in probed(Probe.NOBODY))
        assertProbe(c.on(Event.Wake(opened = false)))
        assertTrue(Action.RetryIn(Connector.RETRY_MS[1]) in probed(Probe.NOBODY))
    }

    @Test fun `results of an ended probe are ignored`() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        val old = c.attempt
        assertEquals(down, c.on(Event.NetworkLost(1)))
        assertEquals(emptyList<Action>(), c.on(Event.Probed(old, Probe.PHONE)))
        assertEquals(emptyList<Action>(), c.on(Event.FullUp(old, true)))
        assertEquals(Phase.NO_NETWORK, c.phase)
        assertEquals(emptyList<Action>(), c.on(Event.RetryDue))
    }

    @Test fun `every network gets a probe, the newest first`() {
        c.on(Event.Network(1, "192.0.2.1"))
        c.on(Event.Network(2, "198.51.100.1"))
        assertProbe(c.on(Event.Auto(true)), "198.51.100.1")
        assertProbe(probed(Probe.NOBODY), "192.0.2.1")
        assertTrue(probed(Probe.NOBODY).last() is Action.RetryIn)
    }

    @Test fun `phone's network gone - tunnel down, back - probe again`() {
        connect()
        assertEquals(down, c.on(Event.NetworkLost(1)))
        assertEquals(Phase.NO_NETWORK, c.phase)
        assertProbe(c.on(Event.Network(2, "192.0.2.77")), "192.0.2.77")
    }

    @Test fun `other networks do not disturb a connection, a new gateway does`() {
        connect()
        assertEquals(emptyList<Action>(), c.on(Event.Network(2, "198.51.100.1")))
        assertEquals(emptyList<Action>(), c.on(Event.NetworkLost(2)))
        assertProbe(c.on(Event.Network(1, "192.0.2.9")), "192.0.2.9")
    }

    @Test fun `silent phone keeps the tunnel`() {
        connect()
        assertEquals(emptyList<Action>(), c.on(Event.PhoneAnswers(false)))
        assertEquals(Phase.SILENT, c.phase)
        assertEquals(emptyList<Action>(), c.on(Event.Wake(opened = false)))
        assertEquals(emptyList<Action>(), c.on(Event.PhoneAnswers(true)))
        assertEquals(Phase.CONNECTED, c.phase)
    }

    @Test fun `disconnect holds on this network only`() {
        connect()
        assertEquals(down, c.on(Event.Disconnect))
        assertEquals(Phase.PAUSED, c.phase)
        assertEquals(emptyList<Action>(), c.on(Event.Wake(opened = true)))
        assertFalse(c.finished)
        c.on(Event.NetworkLost(1))
        c.on(Event.Network(2, hotspot))
        assertEquals(Phase.SEARCHING, c.phase)
    }

    @Test fun `killed by another VPN - only the user starts it again`() {
        connect()
        c.on(Event.Killed)
        assertEquals(Phase.STOPPED, c.phase)
        c.on(Event.Wake(opened = true))
        c.on(Event.NetworkLost(1))
        c.on(Event.Network(2, hotspot))
        assertEquals(Phase.STOPPED, c.phase)
        assertProbe(c.on(Event.Connect), takeOver = true)
    }

    @Test fun `other VPN active is left alone`() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        assertEquals(down, probed(Probe.OTHER_VPN))
        assertEquals(Phase.OTHER_VPN, c.phase)
        assertProbe(c.on(Event.Wake(opened = false)))
    }

    @Test fun `manual connection ends with its network or a failed search`() {
        c.on(Event.Network(1, hotspot))
        assertTrue(c.finished)
        c.on(Event.Connect)
        assertFalse(c.finished)
        probed(Probe.PHONE)
        c.on(Event.FullUp(c.attempt, true))
        assertEquals(down, c.on(Event.NetworkLost(1)))
        assertTrue(c.finished)

        c.on(Event.Network(2, hotspot))
        assertEquals(Phase.OFF, c.phase)
        c.on(Event.Connect)
        failAll()
        assertTrue(c.finished)
        assertEquals(Phase.NOT_FOUND, c.phase)
    }

    @Test fun `manual connect waits for a network`() {
        c.on(Event.Connect)
        assertEquals(Phase.NO_NETWORK, c.phase)
        assertFalse(c.finished)
        c.on(Event.Network(1, hotspot))
        assertEquals(Phase.SEARCHING, c.phase)
    }

    @Test fun `switching auto off keeps a running connection but not a search`() {
        connect()
        assertEquals(emptyList<Action>(), c.on(Event.Auto(false)))
        assertEquals(Phase.CONNECTED, c.phase)
        assertFalse(c.finished)
        assertEquals(down, c.on(Event.Disconnect))
        assertTrue(c.finished)

        c.on(Event.Auto(true))
        assertEquals(Phase.SEARCHING, c.phase)
        assertEquals(down, c.on(Event.Auto(false)))
        assertTrue(c.finished)
    }

    @Test fun `new config replaces the tunnel`() {
        connect()
        assertProbe(c.on(Event.NewConfig))
    }

    @Test fun `full tunnel fails to start - counts as a failed try`() {
        c.on(Event.Auto(true))
        c.on(Event.Network(1, hotspot))
        probed(Probe.PHONE)
        assertTrue(c.on(Event.FullUp(c.attempt, false)).last() is Action.RetryIn)
    }
}
