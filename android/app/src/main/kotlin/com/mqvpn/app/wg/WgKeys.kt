// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.wg

import com.mqvpn.sdk.core.WireGuardKeys
import java.util.Base64

/** WireGuard gateway helpers: keys as base64 (as WireGuard apps show them), device configs. */
object WgKeys {
    /** Gateway subnet 10.66.66.0/24 (host order): the phone is .1, device i is .(2+i). */
    const val NET = 0x0A424200
    const val MTU = 1280
    const val KEEPALIVE_S = 25

    fun encode(k: ByteArray): String = Base64.getEncoder().encodeToString(k)

    fun decode(s: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(s.trim()) }.getOrNull()?.takeIf { it.size == 32 }

    /** A new private key (base64). */
    fun newPrivate(): String = encode(WireGuardKeys.newPrivateKey())

    /** Public key (base64) of a base64 private key, or null. */
    fun publicOf(priv: String): String? = decode(priv)?.let { WireGuardKeys.publicKey(it) }?.let(::encode)

    fun deviceAddress(i: Int): String = "10.66.66.${2 + i}"

    /** wg-quick config for device [i], to paste or scan in the WireGuard app. */
    fun deviceConfig(i: Int, devicePriv: String, gatewayPub: String, endpointHost: String, port: Int, dns: List<String>): String =
        buildString {
            append("[Interface]\n")
            append("PrivateKey = $devicePriv\n")
            // ULA + ::/0 below: the device's IPv6 goes into WireGuard (and is
            // dropped by the gateway) instead of straight out over the hotspot,
            // which Android tethering may give IPv6 – no leak past the tunnel.
            // With only a ULA address Android does not use IPv6 at all (no AAAA).
            append("Address = ${deviceAddress(i)}/32, fd66:66::${2 + i}/128\n")
            val dns4 = dns.filter { ':' !in it }
            if (dns4.isNotEmpty()) append("DNS = ${dns4.joinToString(", ")}\n")
            append("MTU = $MTU\n\n")
            append("[Peer]\n")
            append("PublicKey = $gatewayPub\n")
            append("Endpoint = $endpointHost:$port\n")
            append("AllowedIPs = 0.0.0.0/0, ::/0\n")
            append("PersistentKeepalive = $KEEPALIVE_S\n")
        }
}
