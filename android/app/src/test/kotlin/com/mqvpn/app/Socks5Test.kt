// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.proxy.Socks5Session
import com.mqvpn.app.proxy.UdpRelay
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Socks5Test {
    private val pool = Executors.newCachedThreadPool()
    private val lo = InetAddress.getLoopbackAddress()

    @After
    fun tearDown() {
        pool.shutdownNow()
    }

    /** An echo server that upper-cases what it gets. */
    private fun upperEcho(): ServerSocket {
        val ss = ServerSocket(0, 50, lo)
        pool.submit {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                pool.submit {
                    s.use { c ->
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = c.getInputStream().read(buf)
                            if (n < 0) break
                            c.getOutputStream().write(String(buf, 0, n).uppercase().toByteArray())
                        }
                    }
                }
            }
        }
        return ss
    }

    /** A SOCKS5 proxy on loopback using [Socks5Session] (outbound = plain sockets). */
    private fun proxy(
        user: String = "tab", pass: String = "secret",
        resolve: (String) -> InetAddress = { InetAddress.getByName(it) }, // the targets here are on loopback
    ): ServerSocket {
        val ss = ServerSocket(0, 50, lo)
        pool.submit {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                pool.submit {
                    s.use { c ->
                        Socks5Session(
                            c.getInputStream(), c.getOutputStream(), user, pass,
                            connect = { h, p -> Socket().apply { connect(InetSocketAddress(h, p), 3000) } },
                            udpAssociate = { ip -> UdpRelay(lo, ip, {}, pool, resolve = resolve) },
                            clientIp = c.inetAddress,
                            pool = pool,
                            shutdownClientOutput = { c.shutdownOutput() },
                            resolve = resolve,
                        ).run()
                    }
                }
            }
        }
        return ss
    }

    private fun greet(c: Socket, user: String, pass: String): Int {
        val o = c.getOutputStream()
        val i = DataInputStream(c.getInputStream())
        o.write(byteArrayOf(5, 1, 2))
        assertArrayEquals(byteArrayOf(5, 2), ByteArray(2).also { i.readFully(it) })
        o.write(byteArrayOf(1, user.length.toByte()) + user.toByteArray() + byteArrayOf(pass.length.toByte()) + pass.toByteArray())
        val r = ByteArray(2).also { i.readFully(it) }
        return r[1].toInt()
    }

    private fun request(c: Socket, cmd: Int, host: InetAddress, port: Int): ByteArray {
        c.getOutputStream().write(byteArrayOf(5, cmd.toByte(), 0, 1) + host.address + byteArrayOf((port shr 8).toByte(), port.toByte()))
        return ByteArray(10).also { DataInputStream(c.getInputStream()).readFully(it) }
    }

    @Test
    fun `connect relays both ways`() {
        val echo = upperEcho()
        val px = proxy()
        Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(0, greet(c, "tab", "secret"))
            val rep = request(c, 1, lo, echo.localPort)
            assertEquals(0, rep[1].toInt())
            c.getOutputStream().write("hallo tablet".toByteArray())
            val got = ByteArray(12).also { DataInputStream(c.getInputStream()).readFully(it) }
            assertEquals("HALLO TABLET", String(got))
        }
    }

    @Test
    fun `connect is handed to the fast lane with the resolved target`() {
        val ss = ServerSocket(0, 50, lo)
        val got = java.util.concurrent.LinkedBlockingQueue<Pair<InetAddress, Int>>()
        var session: Socks5Session? = null
        pool.submit {
            val s = ss.accept()
            session = Socks5Session(
                s.getInputStream(), s.getOutputStream(), "tab", "secret",
                connect = { _, _ -> error("must not connect here") },
                udpAssociate = null, clientIp = s.inetAddress, pool = pool,
                handOff = { a, p -> got.put(a to p); true },
                resolve = { InetAddress.getByName(it) },
            ).also { it.run() }
            // the lane owns the socket now: the session left it open
            s.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        }
        Socket(lo, ss.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(0, greet(c, "tab", "secret"))
            val rep = request(c, 1, lo, 4242)
            assertEquals(0, rep[1].toInt())
            assertEquals(lo to 4242, got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(session!!.handedOff)
        }
        ss.close()
    }

    @Test
    fun `the phone itself is not a target`() {
        val echo = upperEcho()
        val px = proxy(resolve = { Socks5Session.resolveTarget(it) })
        for (h in listOf("127.0.0.1", "127.8.8.8", "0.0.0.0")) Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(0, greet(c, "tab", "secret"))
            assertEquals(h, 2, request(c, 1, InetAddress.getByName(h), echo.localPort)[1].toInt())
        }
        for (h in listOf("::1", "::", "::ffff:127.0.0.1", "localhost")) {
            assertTrue(h, runCatching { Socks5Session.resolveTarget(h) }.isFailure)
        }
        assertEquals("192.168.1.5", Socks5Session.resolveTarget("192.168.1.5").hostAddress) // NAS
    }

    @Test
    fun `wrong password is refused`() {
        val px = proxy()
        Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(1, greet(c, "tab", "nope"))
            assertEquals(-1, c.getInputStream().read()) // closed
        }
    }

    @Test
    fun `no auth offered is refused`() {
        val px = proxy()
        Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            c.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0xFF.toByte()), ByteArray(2).also { DataInputStream(c.getInputStream()).readFully(it) })
        }
    }

    @Test
    fun `refused target gives reply 5`() {
        val px = proxy()
        val closedPort = ServerSocket(0, 1, lo).use { it.localPort }
        Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(0, greet(c, "tab", "secret"))
            assertEquals(5, request(c, 1, lo, closedPort)[1].toInt())
        }
    }

    @Test
    fun `udp associate relays datagrams`() {
        // UDP echo target
        val target = DatagramSocket(0, lo)
        pool.submit {
            val b = ByteArray(1500)
            while (!target.isClosed) {
                val p = DatagramPacket(b, b.size)
                runCatching { target.receive(p) }.onFailure { return@submit }
                target.send(DatagramPacket(("re:" + String(p.data, 0, p.length)).toByteArray(), 3 + p.length, p.socketAddress))
            }
        }
        val px = proxy()
        Socket(lo, px.localPort).use { c ->
            c.soTimeout = 5000
            assertEquals(0, greet(c, "tab", "secret"))
            val rep = request(c, 3, InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), 0)
            assertEquals(0, rep[1].toInt())
            val relayPort = ((rep[8].toInt() and 0xFF) shl 8) or (rep[9].toInt() and 0xFF)
            DatagramSocket(0, lo).use { u ->
                u.soTimeout = 5000
                val hdr = byteArrayOf(0, 0, 0, 1) + lo.address + byteArrayOf((target.localPort shr 8).toByte(), target.localPort.toByte())
                val msg = hdr + "dns?".toByteArray()
                u.send(DatagramPacket(msg, msg.size, lo, relayPort))
                val back = DatagramPacket(ByteArray(1500), 1500)
                u.receive(back)
                // header 10 bytes (IPv4) + payload
                assertEquals("re:dns?", String(back.data, 10, back.length - 10))
                assertEquals(target.localPort, ((back.data[8].toInt() and 0xFF) shl 8) or (back.data[9].toInt() and 0xFF))
            }
        }
        target.close()
    }

    @Test
    fun `settings validation`() {
        val base = DemoSettings(serverAddress = "vpn.example.de", serverPort = 8443, authKey = "k")
        assertTrue(base.socksValid())
        assertFalse(base.copy(socksEnabled = true).socksValid()) // no user/pass
        val ok = base.copy(socksEnabled = true, socksUser = "tab", socksPass = "secret")
        assertTrue(ok.socksValid())
        assertEquals(1080, ok.toMqvpnConfig().socksPort)
        assertEquals(0, base.toMqvpnConfig().socksPort)
        assertFalse(ok.copy(socksPort = 80).socksValid())
    }
}
