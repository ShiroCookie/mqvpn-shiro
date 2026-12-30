// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.ui

import com.mqvpn.sdk.core.model.PathInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The newest value at most once per [everyMs], at once when [urgent] (shown, new) says so. The
 * engine publishes its counters ten times a second under traffic; the screens show them per second.
 * Without changes nothing wakes up.
 */
fun <T> StateFlow<T>.calm(everyMs: Long = 1_000, urgent: (T, T) -> Boolean = { _, _ -> false }): Flow<T> = flow {
    while (true) {
        val shown = value
        emit(shown)
        withTimeoutOrNull(everyMs) { first { urgent(shown, it) } }
        first { it != shown }
    }
}

/** A path came, went or changed its state or server address: more than its byte counters moved. */
fun pathsChanged(a: List<PathInfo>, b: List<PathInfo>): Boolean =
    a.size != b.size || a.indices.any {
        a[it].handle != b[it].handle || a[it].status != b[it].status || a[it].serverIp != b[it].serverIp
    }
