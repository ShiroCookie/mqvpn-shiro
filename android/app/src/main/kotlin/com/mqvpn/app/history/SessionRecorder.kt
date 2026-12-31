// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import android.content.Context
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.SettingsRepository
import com.mqvpn.app.data.SplitChoice
import com.mqvpn.app.data.splitChoice
import com.mqvpn.sdk.core.MqvpnManager
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.VpnStats
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records every VPN session into [SessionHistoryStore], independent of the UI:
 * it lives in the application process (started from MqvpnApplication.onCreate)
 * and reads the same process-wide flows the ViewModel does, so a session is
 * recorded even while no activity is open.
 *
 * All work runs on one single-threaded dispatcher, so the accumulator and the
 * store need no locking.
 */
@Singleton
class SessionRecorder(
    private val state: StateFlow<MqvpnState>,
    private val stats: StateFlow<VpnStats>,
    private val paths: StateFlow<List<PathInfo>>,
    private val settings: Flow<DemoSettings>,
    private val store: SessionHistoryStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val nanoClock: () -> Long,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Inject constructor(
        manager: MqvpnManager,
        settingsRepository: SettingsRepository,
        @ApplicationContext context: Context,
    ) : this(
        manager.vpnState, manager.stats, manager.paths, settingsRepository.settings,
        SessionHistoryStore(context.filesDir),
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
        System::currentTimeMillis, System::nanoTime,
    )

    private val _history = MutableStateFlow<List<SessionRecord>>(emptyList())

    /** Finished sessions, newest first. */
    val history: StateFlow<List<SessionRecord>> = _history.asStateFlow()

    private val _live = MutableStateFlow<LiveSession?>(null)

    /** The running session, null = none. */
    val live: StateFlow<LiveSession?> = _live.asStateFlow()

    private var interruptions = InterruptionLog()
    private var current: SessionAccumulator? = null
    private var ticker: Job? = null
    private var wasConnected = false
    private var started = false

    /** Idempotent. Recovers a session the previous process could not finish, then records. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            publish(store.recoverOngoing())
            state.collect { onState(it) }
        }
    }

    /** Sessions from a backup; the ones already here stay. */
    fun merge(sessions: List<SessionRecord>) {
        scope.launch { publish(store.merge(sessions)) }
    }

    fun clear() {
        scope.launch {
            store.clear()
            current?.let { store.saveOngoing(it.snapshot(clock(), EndReason.INTERRUPTED)) }
            publish(emptyList())
        }
    }

    private suspend fun onState(s: MqvpnState) {
        when (s) {
            is MqvpnState.Connected -> {
                if (current == null) {
                    val cfg = settings.firstOrNull()
                    interruptions = InterruptionLog()
                    current = SessionAccumulator(clock(), cfg?.serverAddress.orEmpty(), cfg?.let(::modeLabel).orEmpty())
                }
                interruptions.onTunnelBack(clock())
                publishLive()
                wasConnected = true
                if (ticker?.isActive != true) ticker = scope.launch { tickLoop() }
            }
            is MqvpnState.Reconnecting -> {
                stopTicker()
                if (wasConnected) current?.onReconnect()
                wasConnected = false
                tunnelLost()
            }
            is MqvpnState.Connecting -> {
                // mid-session handshake: keep the session, pause sampling
                stopTicker()
                current?.pause()
                wasConnected = false
                tunnelLost()
            }
            is MqvpnState.Disconnected -> finish(EndReason.DISCONNECTED, null)
            is MqvpnState.Error -> finish(EndReason.ERROR, s.error.message)
        }
    }

    private fun finish(reason: EndReason, errorText: String?) {
        stopTicker()
        wasConnected = false
        val acc = current ?: return // never got connected: nothing to record
        current = null
        _live.value = null
        // Last sample: catches the bytes since the final tick. If the service already
        // zeroed the metrics, the counters read that as a reset and keep their totals.
        acc.onTick(nanoClock(), stats.value, paths.value)
        publish(store.add(acc.snapshot(clock(), reason, errorText)))
        store.clearOngoing()
    }

    private suspend fun tickLoop() {
        var n = 0
        while (true) {
            val seenStats = stats.value
            val seenPaths = paths.value
            current?.onTick(nanoClock(), seenStats, seenPaths)
            if (seenPaths.isNotEmpty()) interruptions.onPaths(seenPaths, clock())
            publishLive()
            if (++n % CHECKPOINT_EVERY_TICKS == 0) {
                current?.let { store.saveOngoing(it.snapshot(clock(), EndReason.INTERRUPTED)) }
            }
            delay(1_000)
            // Idle tunnel: nothing to add up, so wake for the next change instead of every
            // second. Total stays under the accumulator's 5 s gap (connected time).
            withTimeoutOrNull(IDLE_EXTRA_MS) {
                combine(stats, paths) { s, p -> s != seenStats || p != seenPaths }.first { it }
            }
        }
    }

    private fun tunnelLost() {
        if (current == null) return // still the first connect
        interruptions.onTunnelLost(clock())
        publishLive()
    }

    private fun publishLive() {
        _live.value = current?.let { LiveSession(it.snapshot(clock(), EndReason.INTERRUPTED), interruptions.items()) }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun publish(oldestFirst: List<SessionRecord>) {
        _history.value = oldestFirst.asReversed().toList()
    }

    internal companion object {
        private const val CHECKPOINT_EVERY_TICKS = 30
        private const val IDLE_EXTRA_MS = 3_000L

        fun modeLabel(s: DemoSettings): String = buildList {
            add(
                when (s.splitChoice()) {
                    SplitChoice.THROUGHPUT -> "Throughput"
                    SplitChoice.LOW_LATENCY -> "Low latency"
                    SplitChoice.REDUNDANT -> "Redundant"
                    SplitChoice.BACKUP -> "Backup"
                },
            )
            if (s.hybridEnabled) add("TCP boost")
            if (s.reorderEnabled) add("Reorder")
            if (s.ackOnFastestPath) add("ACK fastest")
            if (s.bbr3 && !s.redundantEnabled) add("BBR3")
            if (s.nativeEngineLoop) add("Native loop")
            if (s.engineHighPriority) add("High priority")
            if (!s.pathHealth) add("No path health")
            if (!s.idleSleep) add("No idle sleep")
            if (!s.smallUdpCopies) add("No call copies")
        }.joinToString(" · ")
    }
}
