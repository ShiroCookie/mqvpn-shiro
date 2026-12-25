// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.proxy

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService

/** Hands a SOCKS UDP association to the C core (MqvpnVpnService.attachUdpAssoc). */
interface NativeUdp {
    /** [fd] is taken over; [onResult]: id ≥ 0, or < 0 = not taken (fd closed). */
    fun attach(fd: Int, clientIp: ByteArray, blockPort: Int, onResult: (Int) -> Unit)
    fun close(id: Int)
}

/**
 * SOCKS5 UDP ASSOCIATE relay for one client. With [nativeUdp] the C core
 * relays (IPv4 destinations; replies straight back from the tunnel); if it
 * refuses, or without it, the Kotlin loops below do. [toClient] listens on the
 * tethering address (protected: replies bypass the VPN); [toRemote] is an
 * ordinary socket, so its datagrams go through the VPN. Only datagrams from
 * [clientIp] are accepted; fragmented SOCKS datagrams (FRAG != 0) are dropped.
 */
class UdpRelay(
    bindAddr: InetAddress,
    private val clientIp: InetAddress,
    protect: (DatagramSocket) -> Unit,
    private val pool: ExecutorService,
    private val resolve: (String) -> InetAddress = { Socks5Session.resolveTarget(it) },
    /** Destination ports dropped silently (QUIC block: 443). */
    private val blockedPorts: Set<Int> = emptySet(),
    private val nativeUdp: NativeUdp? = null,
) : Closeable {
    private val toClient = DatagramSocket(InetSocketAddress(bindAddr, 0)).also(protect)
    private val remoteLazy = lazy { DatagramSocket() }
    private val toRemote by remoteLazy

    val boundAddress: InetAddress = bindAddr
    val boundPort: Int = toClient.localPort

    @Volatile private var clientPort = -1
    @Volatile private var closed = false
    /** C association id, -1 = relayed here */
    @Volatile var nativeId = -1
        private set

    init {
        val n = nativeUdp
        if (n != null && clientIp is java.net.Inet4Address) {
            val fd = android.os.ParcelFileDescriptor.fromDatagramSocket(toClient).detachFd()
            n.attach(fd, clientIp.address, blockedPorts.firstOrNull() ?: 0) { id ->
                if (id >= 0 && !closed) nativeId = id
                else if (id >= 0) n.close(id)
                else startKotlin()
            }
        } else {
            startKotlin()
        }
    }

    private fun startKotlin() {
        if (closed) return
        pool.submit { loop(::fromClient, toClient) }
        pool.submit { loop(::fromRemote, toRemote) }
    }

    private fun loop(handle: (DatagramPacket) -> Unit, sock: DatagramSocket) {
        val buf = ByteArray(65535)
        while (!closed) {
            val p = DatagramPacket(buf, buf.size)
            try {
                sock.receive(p)
                handle(p)
            } catch (_: Exception) {
                if (closed) return
            }
        }
    }

    private fun fromClient(p: DatagramPacket) {
        if (p.address != clientIp) return
        clientPort = p.port
        val inp = DataInputStream(ByteArrayInputStream(p.data, p.offset, p.length))
        inp.readUnsignedShort() // RSV
        if (inp.readUnsignedByte() != 0) return // FRAG: not supported
        val (host, port) = Socks5Session.readAddress(inp)
        if (port in blockedPorts) return // the client falls back to TCP
        val headerLen = p.length - inp.available()
        val dst = InetSocketAddress(resolve(host), port)
        toRemote.send(DatagramPacket(p.data, p.offset + headerLen, p.length - headerLen, dst))
    }

    private fun fromRemote(p: DatagramPacket) {
        val port = clientPort
        if (port < 0) return
        val hdr = byteArrayOf(0, 0, 0) + Socks5Session.encodeAddress(p.address, p.port)
        val out = hdr + p.data.copyOfRange(p.offset, p.offset + p.length)
        toClient.send(DatagramPacket(out, out.size, clientIp, port))
    }

    override fun close() {
        closed = true
        nativeId.takeIf { it >= 0 }?.let { id -> nativeUdp?.close(id) }
        toClient.close()
        if (remoteLazy.isInitialized()) toRemote.close()
    }
}
