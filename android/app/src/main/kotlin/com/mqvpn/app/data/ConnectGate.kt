// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.data

import com.mqvpn.sdk.core.model.MqvpnConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * True from the Connect tap until the app has handed the config to the service, or the attempt was abandoned.
 * Written only by MqvpnViewModel. From the handoff on, the session state locks the settings.
 */
@Singleton
class ConnectGate @Inject constructor() {
    private val _requested = MutableStateFlow(false)
    val requested: StateFlow<Boolean> = _requested.asStateFlow()

    fun begin() { _requested.value = true }

    fun end() { _requested.value = false }

    private val _active = MutableStateFlow<MqvpnConfig?>(null)
    /** The config the running session was started with; null = none (or not known). */
    val active: StateFlow<MqvpnConfig?> = _active.asStateFlow()

    /** True from an apply until the new session is up: its brief Disconnected is not the end. */
    @Volatile
    var restartPending = false

    fun setActive(c: MqvpnConfig?) { _active.value = c }
}

/** What applying the draft to a running session takes. */
enum class ApplyKind { NONE, PROXY, RECONNECT }

/**
 * NONE: same config (or no session). PROXY: only the hotspot proxy changed,
 * the service restarts that alone. RECONNECT: anything else.
 */
fun applyKind(active: MqvpnConfig?, wanted: MqvpnConfig?): ApplyKind {
    if (active == null || wanted == null || active == wanted) return ApplyKind.NONE
    fun noProxy(c: MqvpnConfig) = c.copy(
        socksPort = 0, socksUser = "", socksPass = "", socksBlockQuic = false,
        wgPort = 0, wgPrivateKey = "", wgPeers = emptyList(),
    )
    return if (noProxy(active) == noProxy(wanted)) ApplyKind.PROXY else ApplyKind.RECONNECT
}
