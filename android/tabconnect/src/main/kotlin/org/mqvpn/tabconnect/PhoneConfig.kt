// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import java.net.Inet4Address
import java.net.InetAddress

/** The config shown by the phone (WgKeys.deviceConfig), and the two tunnels made from it. */
class PhoneConfig private constructor(private val conf: Config, private val port: Int) {
    private val peer get() = conf.peers.single()

    /**
     * Only [PHONE_IP], no DNS, and only for our own app: Android resets the connections of
     * every app a VPN covers when it comes and goes, which a foreign Wi-Fi must not notice.
     */
    fun probe(gateway: String, ownPackage: String): Config = config(
        Interface.Builder()
            .setKeyPair(conf.`interface`.keyPair)
            .addAddresses(conf.`interface`.addresses)
            .includeApplication(ownPackage)
            .build(),
        gateway, listOf(InetNetwork.parse("$PHONE_IP/32")),
    )

    /** The phone's config as it is, but with the current gateway and without keepalive. */
    fun full(gateway: String): Config = config(conf.`interface`, gateway, peer.allowedIps)

    private fun config(iface: Interface, gateway: String, allowed: Collection<InetNetwork>): Config {
        val p = Peer.Builder()
            .setPublicKey(peer.publicKey)
            .setEndpoint(InetEndpoint.parse("$gateway:$port"))
            .addAllowedIps(allowed)
        peer.preSharedKey.ifPresent { p.setPreSharedKey(it) }
        return Config.Builder().setInterface(iface).addPeer(p.build()).build()
    }

    companion object {
        /** The phone inside the tunnel; it answers ping itself. */
        const val PHONE_IP = "10.66.66.1"

        /** @throws IllegalArgumentException with a message for the user (never with a key in it) */
        fun parse(text: String): PhoneConfig {
            val c = try {
                Config.parse(text.reader().buffered())
            } catch (e: BadConfigException) {
                throw IllegalArgumentException("Not a WireGuard config (${e.section.getName()} ${e.location.getName()})".trim())
            }
            val port = c.peers.singleOrNull()?.endpoint?.orElse(null)?.port
            val ours = c.`interface`.addresses.any { it.address.hostAddress.orEmpty().startsWith("10.66.66.") }
            require(port != null && ours) { "This is not a config from the phone's mqvpn app" }
            return PhoneConfig(c, port)
        }
    }
}

/** IPv4 default gateway from a network's routes (prefix length, gateway): the phone, if it is its hotspot. */
fun defaultGateway(routes: List<Pair<Int, InetAddress?>>): String? =
    routes.firstOrNull { (prefix, gw) -> prefix == 0 && gw is Inet4Address && !gw.isAnyLocalAddress }?.second?.hostAddress
