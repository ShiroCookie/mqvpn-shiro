// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.network

import android.net.Network
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress

/**
 * Creates UDP sockets bound to a specific [Network] and returns a raw fd
 * with ownership transferred to the caller.
 *
 * Important design constraints:
 * - Uses [Network.bindSocket] (NOT protect()) for VPN bypass + network pinning.
 *   bindSocket() and protect() must not both be called — they conflict on some devices.
 *   When network is null, falls back to protect().
 * - Sockets must NOT be in connected state (no DatagramSocket.connect()).
 *   libmqvpn uses sendto() with explicit peer address; connected sockets
 *   return EISCONN on sendto() with an address.
 */
object PathBinder {

    private const val TAG = "PathBinder"

    /** A bound path socket and, when it should talk IPv6, the server's IPv6 address. */
    data class Bound(val fd: Int, val ipv6Peer: Inet6Address?)

    /**
     * The server's native IPv6 address as seen on this network, or null: no
     * AAAA, or only a DNS64-synthesized one (64:ff9b::/96, or the A record
     * embedded in the last 32 bits) – going there would be NAT64, no better
     * than IPv4 via CLAT.
     */
    fun nativeIpv6(addrs: List<InetAddress>): Inet6Address? {
        val v4 = addrs.filterIsInstance<Inet4Address>().map { it.address.toList() }
        return addrs.filterIsInstance<Inet6Address>().firstOrNull { a ->
            val b = a.address
            val wellKnown = b[0] == 0.toByte() && b[1] == 0x64.toByte() && b[2] == 0xff.toByte() && b[3] == 0x9b.toByte()
            !a.isLinkLocalAddress && !a.isSiteLocalAddress && !a.isLoopbackAddress && !wellKnown &&
                b.copyOfRange(12, 16).toList() !in v4
        }
    }

    /**
     * Like [bindAndDetachUdp], but on a network that reaches the server over
     * native IPv6 the socket is a dual-stack IPv6 one and [Bound.ipv6Peer]
     * says where to send (the core falls back to the IPv4 address, mapped,
     * if that path does not come up). Otherwise exactly [bindAndDetachUdp].
     */
    fun bindAndDetachUdpPreferV6(
        network: Network,
        remoteHost: String,
        protector: ((Int) -> Boolean)? = null,
    ): Bound = try {
        val v6 = nativeIpv6(network.getAllByName(remoteHost).toList())
        if (v6 == null) {
            Bound(doBindAndDetach(network, remoteHost, protector), null)
        } else {
            val sock = DatagramSocket(null as SocketAddress?)
            network.bindSocket(sock)
            sock.bind(InetSocketAddress(Inet6Address.getByName("::"), 0)) // dual-stack (V6ONLY off)
            val pfd = ParcelFileDescriptor.fromDatagramSocket(sock)
            val rawFd = pfd.dup().detachFd()
            pfd.close()
            sock.close()
            Bound(rawFd, v6)
        }
    } catch (e: Exception) {
        Log.e(TAG, "bindAndDetachUdpPreferV6 failed: ${e.message}", e)
        Bound(-1, null)
    }

    /** The first IPv4 address, else the first address (IPv6-only server). */
    fun preferIpv4(addrs: List<InetAddress>): InetAddress =
        addrs.firstOrNull { it is Inet4Address } ?: addrs.first()

    /** [host]'s address as seen on [network], IPv4 first ([preferIpv4]); null = lookup failed. Blocking. */
    fun resolve(network: Network, host: String): String? = try {
        preferIpv4(network.getAllByName(host).toList()).hostAddress
    } catch (e: Exception) {
        Log.w(TAG, "lookup of the server failed on $network: ${e.message}")
        null
    }

    /**
     * Create a UDP socket bound to [network], returning a detached raw fd.
     *
     * FD ownership transfer (8 steps):
     * 1. DatagramSocket(null) — socket owns fd1
     * 2. network.bindSocket(socket) — kernel sets SO_MARK
     * 3. socket.bind(ephemeral port)
     * 4. ParcelFileDescriptor.fromDatagramSocket — pfd wraps fd1 (a dup of it
     *    from API 29)
     * 5. pfd.dup() → dupPfd with fd2
     * 6. dupPfd.detachFd() → rawFd (caller owns fd2)
     * 7. pfd.close(), socket.close() — close the originals
     * 8. return rawFd
     *
     * @param network Network to bind to, or null for default network.
     * @param protector VpnService.protect() callback, used only when network is null.
     * @return Raw fd (the caller owns it and must close it), or -1 on error.
     */
    fun bindAndDetachUdp(
        network: Network?,
        remoteHost: String,
        remotePort: Int,
        protector: ((Int) -> Boolean)? = null,
    ): Int {
        return try {
            doBindAndDetach(network, remoteHost, protector)
        } catch (e: Exception) {
            Log.e(TAG, "bindAndDetachUdp failed: ${e.message}", e)
            -1
        }
    }

    /**
     * Create a UDP socket with a specific local address.
     * AF is determined from [localAddr].
     *
     * @return Raw fd (the caller owns it and must close it), or -1 on error.
     */
    fun bindAndDetachUdpByLocalAddr(
        localAddr: InetAddress,
        remoteHost: String,
        remotePort: Int,
        protector: ((Int) -> Boolean)? = null,
        interfaceName: String? = null,
    ): Int {
        return try {
            doBindAndDetachLocal(localAddr, interfaceName, protector)
        } catch (e: Exception) {
            Log.e(TAG, "bindAndDetachUdpByLocalAddr failed: ${e.message}", e)
            -1
        }
    }

    private fun doBindAndDetach(
        network: Network?,
        remoteHost: String,
        protector: ((Int) -> Boolean)?,
    ): Int {
        // AF selection: resolve remoteHost on the target network.
        // On IPv6-only networks with NAT64, Network.getByName() returns
        // DNS64-synthesized IPv6 addresses for IPv4-only hostnames.
        // IPv4 whenever the server has an IPv4 address (as the native
        // clientSetServerAddr): the peer address is shared by all paths, so a
        // DNS64/AAAA answer on one network must not pick IPv6 here while the
        // peer is IPv4 (or the other way round on a later network).
        val all = if (network != null) {
            network.getAllByName(remoteHost)
        } else {
            InetAddress.getAllByName(remoteHost)
        }
        val serverAddr = preferIpv4(all.toList())
        val useIpv6 = serverAddr is Inet6Address

        // Step 1: Create unbound socket
        val sock = DatagramSocket(null as SocketAddress?)

        // Step 2: Bind to network (VPN bypass + network pinning)
        if (network != null) {
            network.bindSocket(sock)
        }

        // Step 3: Bind to ephemeral port with matching AF
        val localBind = if (useIpv6) {
            InetSocketAddress(Inet6Address.getByName("::"), 0)
        } else {
            InetSocketAddress(0)
        }
        sock.bind(localBind)

        // Step 4: Wrap the socket's fd in a ParcelFileDescriptor
        val pfd = ParcelFileDescriptor.fromDatagramSocket(sock)

        // If network is null, use protect() for VPN bypass
        if (network == null && protector != null) {
            protector(pfd.fd)
        }

        // Steps 5-6: Dup and detach
        val dupPfd = pfd.dup()
        val rawFd = dupPfd.detachFd()

        // Step 7: Close originals
        pfd.close()
        // From API 29 fromDatagramSocket holds a dup, so the socket's own fd
        // must still be closed; before that (minSdk is 26) the pfd wrapped the
        // socket's fd itself and this second close finds it closed. rawFd is a
        // separate dup either way.
        sock.close()

        // Step 8: Return raw fd
        return rawFd
    }

    private fun doBindAndDetachLocal(
        localAddr: InetAddress,
        interfaceName: String?,
        protector: ((Int) -> Boolean)?,
    ): Int {
        val sock = DatagramSocket(null as SocketAddress?)
        sock.bind(InetSocketAddress(localAddr, 0))

        val pfd = ParcelFileDescriptor.fromDatagramSocket(sock)

        // Set IPV6_UNICAST_IF for IPv6 sockets to pin outgoing interface.
        // Needed for Cellular IPv6 multipath — ensures packets egress
        // the correct interface, not the default route.
        if (localAddr is Inet6Address && interfaceName != null) {
            try {
                val iface = NetworkInterface.getByName(interfaceName)
                if (iface != null) {
                    Os.setsockoptInt(
                        pfd.fileDescriptor,
                        OsConstants.IPPROTO_IPV6,
                        IPV6_UNICAST_IF,
                        iface.index,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "IPV6_UNICAST_IF failed for $interfaceName: ${e.message}")
            }
        }

        if (protector != null) {
            protector(pfd.fd)
        }

        val dupPfd = pfd.dup()
        val rawFd = dupPfd.detachFd()

        pfd.close()
        sock.close()

        return rawFd
    }

    // IPV6_UNICAST_IF is not exposed in OsConstants; Linux value = 76
    private const val IPV6_UNICAST_IF = 76
}
