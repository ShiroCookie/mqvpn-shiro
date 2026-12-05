// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core

import com.mqvpn.sdk.native_.NativeBridge
import java.security.SecureRandom

/** X25519 keys for the WireGuard gateway ([MqvpnVpnService.startWgGateway]). */
object WireGuardKeys {
    /** A new 32-byte private key, clamped as X25519 (and WireGuard) expects. */
    fun newPrivateKey(): ByteArray = ByteArray(32).also {
        SecureRandom().nextBytes(it)
        it[0] = (it[0].toInt() and 248).toByte()
        it[31] = ((it[31].toInt() and 127) or 64).toByte()
    }

    /** Public key of [priv]; null when the native library has no WireGuard support. */
    fun publicKey(priv: ByteArray): ByteArray? = runCatching { NativeBridge.wgPublicKey(priv) }.getOrNull()
}
