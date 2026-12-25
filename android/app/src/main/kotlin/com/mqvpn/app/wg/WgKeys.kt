// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.wg

import com.mqvpn.sdk.core.WireGuardKeys
import java.util.Base64

/** WireGuard gateway helpers: keys as base64 (as WireGuard apps show them), device configs. */
object WgKeys {
    /** Gateway subnet 10.66.66.0/24 (host order): the phone is .1, device i is .(2+i). */
    const val NET = 0x0A424200
    const val MTU = 1280

    fun encode(k: ByteArray): String = Base64.getEncoder().encodeToString(k)

    fun decode(s: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(s.trim()) }.getOrNull()?.takeIf { it.size == 32 }

    /** A new private key (base64). */
    fun newPrivate(): String = encode(WireGuardKeys.newPrivateKey())

    /** Public key (base64) of a base64 private key, or null. */
    fun publicOf(priv: String): String? = decode(priv)?.let { WireGuardKeys.publicKey(it) }?.let(::encode)

    fun deviceAddress(i: Int): String = "10.66.66.${2 + i}"

    fun deviceAddress6(i: Int): String = "2001:db8:66:66::${Integer.toHexString(2 + i)}"

    /** wg-quick config for device [i], to paste or scan in the WireGuard app. */
    fun deviceConfig(i: Int, devicePriv: String, gatewayPub: String, endpointHost: String, port: Int, dns: List<String>): String =
        buildString {
            append("[Interface]\n")
            append("PrivateKey = $devicePriv\n")
            // IPv6 too: a global-looking address (2001:db8:66:66::/64, NATed
            // by the gateway onto the phone's tunnel IPv6) so Android uses it;
            // ::/0 below keeps the hotspot's own IPv6 from bypassing the tunnel
            append("Address = ${deviceAddress(i)}/32, ${deviceAddress6(i)}/128\n")
            if (dns.isNotEmpty()) append("DNS = ${dns.joinToString(", ")}\n")
            append("MTU = $MTU\n\n")
            append("[Peer]\n")
            append("PublicKey = $gatewayPub\n")
            append("Endpoint = $endpointHost:$port\n")
            append("AllowedIPs = 0.0.0.0/0, ::/0\n")
            // no PersistentKeepalive: device and phone share the hotspot's network, no NAT to
            // keep open, and it would wake both every few seconds
        }
}
