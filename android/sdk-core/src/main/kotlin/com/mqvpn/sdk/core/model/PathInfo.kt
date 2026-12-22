// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core.model

/**
 * Per-path information from libmqvpn.
 */
data class PathInfo(
    val handle: Long,
    val status: Int,
    val iface: String,
    val bytesTx: Long,
    val bytesRx: Long,
    val srttMs: Long,
    /** The server address this path sends to right now (IPv4 or IPv6), "" = not known. */
    val serverIp: String = "",
)
