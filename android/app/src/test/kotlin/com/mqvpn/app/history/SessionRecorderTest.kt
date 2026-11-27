// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import com.mqvpn.app.data.DemoSettings
import com.mqvpn.sdk.core.model.MqvpnError
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.ReconnectInfo
import com.mqvpn.sdk.core.model.TunnelInfo
import com.mqvpn.sdk.core.model.VpnStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRecorderTest {

    private val info = TunnelInfo("10.0.0.2", 24, "10.0.0.1", 24, 1280)

    @Test
    fun recordsOneSessionAcrossAReconnectAndIgnoresFailedConnects() = runTest {
        val dir = Files.createTempDirectory("rec").toFile()
        val state = MutableStateFlow<MqvpnState>(MqvpnState.Disconnected)
        val stats = MutableStateFlow(VpnStats())
        val paths = MutableStateFlow<List<PathInfo>>(emptyList())
        var nanos = 0L
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        // the previous process died mid-session
        SessionHistoryStore(dir).saveOngoing(SessionRecord(1, 2, EndReason.DISCONNECTED))

        val rec = SessionRecorder(
            state, stats, paths, flowOf(DemoSettings(serverAddress = "vpn.example.org:8443")),
            SessionHistoryStore(dir), scope, { testScheduler.currentTime }, { nanos },
        )
        rec.start(); runCurrent()
        assertEquals(listOf(EndReason.INTERRUPTED), rec.history.value.map { it.endReason })

        state.value = MqvpnState.Connected(info); runCurrent()
        nanos = 1_000_000_000
        stats.value = VpnStats(bytesRx = 1_250_000, bytesTx = 10_000, srttMs = 40)
        paths.value = listOf(PathInfo(1, 1, "wlan0", 4_000, 500_000, 40), PathInfo(2, 1, "rmnet_data1", 6_000, 750_000, 50))
        advanceTimeBy(1_001); runCurrent()

        state.value = MqvpnState.Reconnecting(ReconnectInfo(1)); runCurrent()
        state.value = MqvpnState.Connecting; runCurrent()
        state.value = MqvpnState.Connected(info); runCurrent()
        nanos = 20_000_000_000
        stats.value = VpnStats(bytesRx = 1_000_000) // new tunnel: counters restarted
        state.value = MqvpnState.Disconnected; runCurrent()

        // a connect that fails before Connected records nothing
        state.value = MqvpnState.Connecting; runCurrent()
        state.value = MqvpnState.Error(MqvpnError.TlsError("bad cert")); runCurrent()

        val h = rec.history.value
        assertEquals(2, h.size)
        val r = h.first() // newest first
        assertEquals(EndReason.DISCONNECTED, r.endReason)
        assertEquals(2_250_000, r.bytesRx)
        assertEquals(1, r.reconnects)
        assertEquals(1_000, r.connectedMs)
        assertEquals(10_000_000, r.peakDlBps)
        assertEquals("vpn.example.org:8443", r.server)
        assertEquals(listOf("wlan0", "rmnet_data1"), r.paths.map { it.iface })
        assertEquals(2, SessionHistoryStore(dir).load().size)
        assertFalse(File(dir, "session_ongoing.tsv").exists())

        scope.cancel()
        dir.deleteRecursively()
    }
}
