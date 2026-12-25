// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.proxy.HttpProxySession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class HttpProxyTest {
    private val pool = Executors.newCachedThreadPool()
    private val auth = "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString("u:secret".toByteArray())

    private fun session(req: String, out: ByteArrayOutputStream, handOff: ((InetAddress, Int) -> Boolean)? = null,
                        connect: (String, Int) -> Socket = { _, _ -> error("no connect") }) =
        HttpProxySession(ByteArrayInputStream(req.toByteArray()), out, "u", "secret", connect, pool,
            handOff = handOff, resolve = { InetAddress.getByName("127.0.0.1") })

    @Test
    fun withoutLoginAsksForIt() {
        val out = ByteArrayOutputStream()
        session("CONNECT example.org:443 HTTP/1.1\r\nHost: example.org:443\r\n\r\n", out).run()
        assertTrue(out.toString().startsWith("HTTP/1.1 407"))
    }

    @Test
    fun connectGoesToTheNativeLaneWithoutReadingPastTheHeader() {
        val out = ByteArrayOutputStream()
        var got: Pair<InetAddress, Int>? = null
        val s = session("CONNECT example.org:8443 HTTP/1.1\r\n$auth\r\n\r\nTLS…", out, handOff = { a, p -> got = a to p; true })
        s.run()
        assertTrue(s.handedOff)
        assertEquals(8443, got!!.second)
        assertEquals("", out.toString()) // the lane writes "200 Connection established"
    }

    @Test
    fun plainHttpIsForwardedInOriginForm() {
        val srv = ServerSocket(0)
        var seen = ""
        thread {
            srv.accept().use { c ->
                val b = StringBuilder()
                val inp = c.getInputStream()
                while (!b.endsWith("\r\n\r\n")) b.append(inp.read().toChar())
                seen = b.toString()
                c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi".toByteArray())
            }
        }
        val out = ByteArrayOutputStream()
        session("GET http://example.org/a?b=1 HTTP/1.1\r\nHost: example.org\r\n$auth\r\nConnection: keep-alive\r\n\r\n", out,
            connect = { _, _ -> Socket("127.0.0.1", srv.localPort) }).run()
        assertTrue(seen, seen.startsWith("GET /a?b=1 HTTP/1.1\r\n"))
        assertTrue(!seen.contains("Proxy-Authorization"))
        assertTrue(seen.contains("Connection: close"))
        assertTrue(out.toString().endsWith("hi"))
        srv.close()
    }

    @Test
    fun thePhoneItselfIsNotATarget() {
        for (req in listOf("GET http://127.0.0.1:8080/ HTTP/1.1", "GET http://[::1]/ HTTP/1.1", "CONNECT localhost:22 HTTP/1.1")) {
            val out = ByteArrayOutputStream()
            HttpProxySession(ByteArrayInputStream("$req\r\n$auth\r\n\r\n".toByteArray()), out, "u", "secret",
                { _, _ -> error("no connect") }, pool, handOff = { _, _ -> error("no hand-off") }).run()
            assertTrue(req, out.toString().startsWith("HTTP/1.1 403"))
        }
    }

    @Test
    fun hostPortParsing() {
        assertEquals("example.org" to 443, HttpProxySession.splitHostPort("example.org:443", 80))
        assertEquals("::1" to 8443, HttpProxySession.splitHostPort("[::1]:8443", 80))
        assertEquals(null, HttpProxySession.splitHostPort("x:99999", 80))
    }
}
