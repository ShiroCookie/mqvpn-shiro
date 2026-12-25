// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.proxy

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ExecutorService

/**
 * One SOCKS5 client connection (RFC 1928 + username/password, RFC 1929):
 * greeting → auth → CONNECT (relay both ways) or UDP ASSOCIATE (relay
 * datagrams while this control connection stays open). Plain streams, so the
 * protocol is testable on the JVM; the Android listener supplies the streams
 * of an accepted (VPN-protected) socket.
 */
class Socks5Session(
    input: InputStream,
    private val output: OutputStream,
    private val user: String,
    private val pass: String,
    /** Opens the outbound TCP connection (through the VPN). */
    private val connect: (host: String, port: Int) -> Socket,
    /** Starts a UDP relay for this client, or null when UDP is not offered. */
    private val udpAssociate: ((clientIp: InetAddress) -> UdpRelay)?,
    private val clientIp: InetAddress,
    private val pool: ExecutorService,
    /** Half-close toward the client once the remote side has ended (EOF). */
    private val shutdownClientOutput: () -> Unit = { output.close() },
    /** Called once the session is done (both directions closed). */
    private val onClose: () -> Unit = {},
    /**
     * Fast path (native stream lane): takes over the client socket for a
     * CONNECT to the resolved address; true = handed off, the session must
     * not touch or close the socket any more (the reply comes from there).
     */
    private val handOff: ((addr: InetAddress, port: Int) -> Boolean)? = null,
    private val resolve: (String) -> InetAddress = { resolveTarget(it) },
    /** Login and request are read: the time limit for them ends. */
    private val onRequest: () -> Unit = {},
) {
    /** True once [handOff] took the socket. */
    @Volatile
    var handedOff = false
        private set

    private val inp = DataInputStream(input)

    fun run() {
        try {
            if (!handshake()) return
            request()
        } catch (_: IOException) {
            // client went away / malformed: just close
        } finally {
            onClose()
        }
    }

    private fun handshake(): Boolean {
        if (inp.readUnsignedByte() != VER) return false
        val n = inp.readUnsignedByte()
        val methods = ByteArray(n).also { inp.readFully(it) }
        if (methods.none { it.toInt() == METHOD_USERPASS }) {
            output.write(byteArrayOf(VER.toByte(), NO_ACCEPTABLE.toByte()))
            output.flush()
            return false
        }
        output.write(byteArrayOf(VER.toByte(), METHOD_USERPASS.toByte()))
        output.flush()
        // RFC 1929
        if (inp.readUnsignedByte() != 1) return false
        val u = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }, Charsets.UTF_8)
        val p = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }, Charsets.UTF_8)
        val ok = constantTimeEquals(u, user) and constantTimeEquals(p, pass)
        output.write(byteArrayOf(1, if (ok) 0 else 1))
        output.flush()
        return ok
    }

    private fun request() {
        if (inp.readUnsignedByte() != VER) return
        val cmd = inp.readUnsignedByte()
        inp.readUnsignedByte() // RSV
        val (host, port) = readAddress(inp)
        onRequest()
        when (cmd) {
            CMD_CONNECT -> doConnect(host, port)
            CMD_UDP_ASSOCIATE -> doUdp()
            else -> reply(REP_CMD_NOT_SUPPORTED)
        }
    }

    private fun doConnect(host: String, port: Int) {
        val addr = try {
            resolve(host) // system DNS = through the tunnel
        } catch (e: Exception) {
            reply(replyFor(e))
            return
        }
        if (handOff?.invoke(addr, port) == true) {
            handedOff = true
            return
        }
        val remote = try {
            connect(addr.hostAddress!!, port)
        } catch (e: Exception) {
            reply(replyFor(e))
            return
        }
        remote.use { r ->
            reply(REP_OK)
            relay(inp, output, r, pool, shutdownClientOutput)
        }
    }

    private fun doUdp() {
        val factory = udpAssociate ?: run { reply(REP_CMD_NOT_SUPPORTED); return }
        val relay = try {
            factory(clientIp)
        } catch (_: Exception) {
            reply(REP_GENERAL_FAILURE)
            return
        }
        relay.use {
            reply(REP_OK, it.boundAddress, it.boundPort)
            // The association lives as long as the control connection.
            try {
                while (inp.read() >= 0) { /* ignore */ }
            } catch (_: IOException) {
            }
        }
    }

    private fun reply(rep: Int, addr: InetAddress? = null, port: Int = 0) {
        val a = (addr as? Inet4Address)?.address ?: byteArrayOf(0, 0, 0, 0)
        output.write(byteArrayOf(VER.toByte(), rep.toByte(), 0, ATYP_IPV4.toByte()) + a +
            byteArrayOf((port shr 8).toByte(), port.toByte()))
        output.flush()
    }

    companion object {
        const val VER = 5
        const val METHOD_USERPASS = 2
        const val NO_ACCEPTABLE = 0xFF
        const val CMD_CONNECT = 1
        const val CMD_UDP_ASSOCIATE = 3
        const val ATYP_IPV4 = 1
        const val ATYP_DOMAIN = 3
        const val ATYP_IPV6 = 4
        const val REP_OK = 0
        const val REP_GENERAL_FAILURE = 1
        const val REP_NOT_ALLOWED = 2
        const val REP_NET_UNREACHABLE = 3
        const val REP_HOST_UNREACHABLE = 4
        const val REP_REFUSED = 5
        const val REP_CMD_NOT_SUPPORTED = 7
        const val REP_ATYP_NOT_SUPPORTED = 8

        /** Reads ATYP + address + port as in a request / UDP header. */
        fun readAddress(inp: DataInputStream): Pair<String, Int> {
            val host = when (inp.readUnsignedByte()) {
                ATYP_IPV4 -> InetAddress.getByAddress(ByteArray(4).also { inp.readFully(it) }).hostAddress!!
                ATYP_IPV6 -> InetAddress.getByAddress(ByteArray(16).also { inp.readFully(it) }).hostAddress!!
                ATYP_DOMAIN -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }, Charsets.US_ASCII)
                else -> throw IOException("bad ATYP")
            }
            val port = inp.readUnsignedShort()
            return host to port
        }

        /** ATYP + address + port for a UDP reply header. */
        fun encodeAddress(addr: InetAddress, port: Int): ByteArray {
            val (t, b) = if (addr is Inet6Address) ATYP_IPV6 to addr.address else ATYP_IPV4 to addr.address
            return byteArrayOf(t.toByte()) + b + byteArrayOf((port shr 8).toByte(), port.toByte())
        }

        /**
         * The address a client asked for. Never this phone itself (loopback, 0.0.0.0):
         * apps offer services there that trust every caller. Private networks stay
         * allowed (NAS behind the tunnel). Connect to the result, not to the name again.
         */
        fun resolveTarget(host: String): InetAddress = allowed(InetAddress.getByName(host))

        internal fun allowed(a: InetAddress): InetAddress =
            if (a.isLoopbackAddress || a.isAnyLocalAddress) throw BlockedTargetException() else a

        fun replyFor(e: Exception): Int = when (e) {
            is BlockedTargetException -> REP_NOT_ALLOWED
            is java.net.ConnectException -> REP_REFUSED
            is java.net.NoRouteToHostException -> REP_HOST_UNREACHABLE
            is java.net.UnknownHostException -> REP_HOST_UNREACHABLE
            is java.net.SocketTimeoutException -> REP_HOST_UNREACHABLE
            else -> REP_GENERAL_FAILURE
        }

        /** Both directions between an answered client and [r] until both ended. */
        fun relay(inp: InputStream, output: OutputStream, r: Socket, pool: ExecutorService, shutdownClientOutput: () -> Unit) {
            val rin = r.getInputStream()
            val rout = r.getOutputStream()
            // remote → client on a pool thread, client → remote here
            val back = pool.submit {
                try {
                    copy(rin, output)
                } catch (_: IOException) {
                } finally {
                    runCatching { shutdownClientOutput() }
                    runCatching { r.shutdownInput() }
                }
            }
            try {
                copy(inp, rout)
            } catch (_: IOException) {
            } finally {
                runCatching { r.shutdownOutput() }
            }
            runCatching { back.get() }
        }

        /** SOCKS5 reply with a 0.0.0.0:0 bound address. */
        fun replyBytes(rep: Int): ByteArray = byteArrayOf(VER.toByte(), rep.toByte(), 0, ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0)

        fun copy(from: InputStream, to: OutputStream) {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = from.read(buf)
                if (n < 0) return
                to.write(buf, 0, n)
                to.flush()
            }
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean {
            val x = a.toByteArray()
            val y = b.toByteArray()
            var d = x.size xor y.size
            for (i in 0 until maxOf(x.size, y.size)) d = d or ((x.getOrElse(i) { 0 }.toInt()) xor (y.getOrElse(i) { 0 }.toInt()))
            return d == 0
        }
    }
}

/** The client asked for the phone itself, see [Socks5Session.resolveTarget]. */
class BlockedTargetException : IOException("target not allowed")
