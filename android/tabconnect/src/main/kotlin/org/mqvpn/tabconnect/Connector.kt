// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

enum class Phase {
    /** Not connected and nothing planned. */
    OFF,
    NO_NETWORK,
    /** Probing a network's gateway, or switching to the full tunnel after it answered. */
    SEARCHING,
    /** Nobody answered; the next try is scheduled. */
    WAITING,
    /** Gave up until the network changes, the screen turns on or the app is opened. */
    NOT_FOUND,
    CONNECTED,
    /** Tunnel up, but the phone's gateway does not answer. */
    SILENT,
    /** "Disconnect" while automatic: off until another network or "Connect". */
    PAUSED,
    /** Another VPN app is active: left alone. */
    OTHER_VPN,
    /** Android or another VPN app ended our tunnel: off until "Connect". */
    STOPPED,
    NO_CONSENT,
}

enum class Probe { PHONE, NOBODY, OTHER_VPN, NO_CONSENT }

sealed interface Event {
    data class Auto(val on: Boolean) : Event
    data object Connect : Event
    data object Disconnect : Event
    /** The stored config changed. */
    data object NewConfig : Event
    /** Current IPv4 gateway of a (non-VPN) network; null = it has none. */
    data class Network(val id: Long, val gateway: String?) : Event
    data class NetworkLost(val id: Long) : Event
    data class Probed(val attempt: Int, val result: Probe) : Event
    data class FullUp(val attempt: Int, val ok: Boolean) : Event
    data object RetryDue : Event
    /** Screen on, or (with [opened]) the app was opened. */
    data class Wake(val opened: Boolean) : Event
    data class PhoneAnswers(val yes: Boolean) : Event
    /** The tunnel ended without us ending it. */
    data object Killed : Event
}

sealed interface Action {
    /** Replaces any tunnel by the probe tunnel, answers with [Event.Probed]. */
    data class StartProbe(val attempt: Int, val gateway: String, val takeOver: Boolean) : Action
    /** Replaces the probe tunnel by the full one, answers with [Event.FullUp]. */
    data class StartFull(val attempt: Int, val gateway: String) : Action
    /** Tunnel down; also ends a probe under way. */
    data object Down : Action
    /** Replaces an earlier retry. */
    data class RetryIn(val ms: Long) : Action
    data object CancelRetry : Action
}

/**
 * Decides when to look for the phone and when to connect. No Android, no clock, no
 * threads: the service feeds events in and carries out the returned actions in order.
 */
class Connector {
    var phase = Phase.OFF
        private set
    /** The phone (or candidate) the current phase is about. */
    var gateway: String? = null
        private set
    /** Number of the current probe/tunnel; results of older ones are ignored. */
    var attempt = 0
        private set

    val linked get() = phase == Phase.CONNECTED || phase == Phase.SILENT
    /** Nothing left to watch for: the service can end. */
    val finished get() = !auto && !manual

    private enum class Hold { USER, KILLED }

    private var auto = false
    private var manual = false // "Connect" with auto off: one session
    private var hold: Hold? = null
    private val nets = LinkedHashMap<Long, String>() // newest last
    private var target: Long? = null
    private val tried = HashSet<Long>() // networks probed in this round
    private var round = 0
    private var ladder = false // go on with RETRY_MS after a failed round
    private val out = ArrayList<Action>()

    private val wanted get() = !finished && hold == null
    private val active get() = linked || phase == Phase.SEARCHING

    fun on(e: Event): List<Action> {
        out.clear()
        when (e) {
            is Event.Auto -> onAuto(e.on)
            Event.Connect -> {
                hold = null
                manual = !auto
                if (!linked) search(takeOver = true)
            }
            Event.Disconnect -> {
                manual = false
                if (auto) hold = Hold.USER
                stop(if (auto) Phase.PAUSED else Phase.OFF)
            }
            Event.NewConfig -> if (wanted) search()
            is Event.Network -> onNetwork(e.id, e.gateway)
            is Event.NetworkLost -> onNetwork(e.id, null)
            is Event.Probed -> if (e.attempt == attempt && phase == Phase.SEARCHING) when (e.result) {
                Probe.PHONE -> out += Action.StartFull(attempt, gateway!!)
                Probe.NOBODY -> probeNext()
                Probe.OTHER_VPN -> giveUp(Phase.OTHER_VPN)
                Probe.NO_CONSENT -> giveUp(Phase.NO_CONSENT)
            }
            is Event.FullUp -> if (e.attempt == attempt && phase == Phase.SEARCHING) {
                if (e.ok) phase = Phase.CONNECTED else probeNext()
            }
            Event.RetryDue -> if (phase == Phase.WAITING) probeRound()
            is Event.Wake -> if (wanted) when (phase) {
                Phase.WAITING -> if (e.opened) search() else probeRound()
                // screen on: one look only, not the whole ladder again
                Phase.NOT_FOUND, Phase.OTHER_VPN, Phase.NO_CONSENT -> search(ladder = e.opened)
                else -> {}
            }
            is Event.PhoneAnswers -> if (linked) phase = if (e.yes) Phase.CONNECTED else Phase.SILENT
            Event.Killed -> {
                manual = false
                hold = Hold.KILLED
                stop(Phase.STOPPED)
            }
        }
        return out.toList()
    }

    private fun onAuto(on: Boolean) {
        if (on == auto) return
        auto = on
        if (on) {
            hold = null
            manual = false
            if (!active) search()
        } else if (linked) {
            manual = true // keep this connection
        } else {
            stop(Phase.OFF)
        }
    }

    private fun onNetwork(id: Long, gw: String?) {
        val old = nets[id]
        if (old == gw) return // link properties change often without touching the gateway
        nets.remove(id)
        if (gw != null) nets[id] = gw
        if (old == null && hold == Hold.USER) hold = null
        if (!wanted) return
        when {
            active && target != id -> {}
            active && linked && gw == null && !auto -> {
                manual = false
                stop(Phase.OFF)
            }
            // new network, new address on ours, or ours gone (maybe another one is left)
            active || gw != null -> search()
            nets.isEmpty() -> stop(Phase.NO_NETWORK)
        }
    }

    private fun search(ladder: Boolean = true, takeOver: Boolean = false) {
        this.ladder = ladder
        round = 0
        probeRound(takeOver)
    }

    private fun probeRound(takeOver: Boolean = false) {
        tried.clear()
        if (nets.isEmpty()) stop(Phase.NO_NETWORK) else probeNext(takeOver)
    }

    private fun probeNext(takeOver: Boolean = false) {
        val next = nets.entries.lastOrNull { it.key !in tried }
        if (next != null) {
            tried += next.key
            target = next.key
            gateway = next.value
            attempt++
            phase = Phase.SEARCHING
            out += Action.CancelRetry
            out += Action.StartProbe(attempt, next.value, takeOver)
        } else if (ladder && round < RETRY_MS.size) {
            stop(Phase.WAITING)
            out += Action.RetryIn(RETRY_MS[round++])
        } else {
            giveUp(Phase.NOT_FOUND)
        }
    }

    private fun giveUp(p: Phase) {
        manual = false
        stop(p)
    }

    private fun stop(p: Phase) {
        phase = p
        attempt++
        target = null
        gateway = null
        out += Action.CancelRetry
        out += Action.Down
    }

    companion object {
        /** The phone's mqvpn may start after its hotspot: about 7 minutes of tries. */
        val RETRY_MS = listOf(10_000L, 30_000L, 90_000L, 300_000L)
    }
}
