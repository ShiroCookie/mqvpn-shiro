// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.proxy

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.ExecutorService

/**
 * One HTTP proxy client connection on the same port as SOCKS5 (the server
 * tells them apart by the first byte), for devices that only offer an HTTP
 * proxy setting (Wi-Fi proxy on phones, TVs, consoles). Basic auth with the
 * SOCKS user/password.
 *  - CONNECT host:port (HTTPS and everything else): handed to the native
 *    stream lane like a SOCKS CONNECT (the lane answers "200 Connection
 *    established"), else relayed here.
 *  - GET http://host/… (plain HTTP): one request per connection, forwarded
 *    in origin form with "Connection: close".
 * The header is read byte by byte, so nothing past it is consumed before a
 * hand-off.
 */
class HttpProxySession(
    private val input: InputStream,
    private val output: OutputStream,
    private val user: String,
    private val pass: String,
    private val connect: (host: String, port: Int) -> Socket,
    private val pool: ExecutorService,
    private val shutdownClientOutput: () -> Unit = { output.close() },
    /** Native lane for CONNECT (see [Socks5Session]); true = it owns the socket now. */
    private val handOff: ((addr: InetAddress, port: Int) -> Boolean)? = null,
    private val resolve: (String) -> InetAddress = { Socks5Session.resolveTarget(it) },
    /** Login and request are read: the time limit for them ends. */
    private val onRequest: () -> Unit = {},
) {
    @Volatile
    var handedOff = false
        private set

    fun run() {
        try {
            val head = readHead() ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(' ')
            if (parts.size != 3 || !parts[2].startsWith("HTTP/")) return status(400, "Bad Request")
            val headers = lines.drop(1).filter { it.isNotEmpty() }
            if (!authorized(headers)) {
                output.write(("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                    "Proxy-Authenticate: Basic realm=\"mqvpn\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                output.flush()
                return
            }
            onRequest()
            if (parts[0].equals("CONNECT", ignoreCase = true)) connectTunnel(parts[1])
            else forward(parts[0], parts[1], parts[2], headers)
        } catch (_: IOException) {
            // client went away / malformed
        }
    }

    /** Request line + headers up to the empty line; null on EOF or > 32 KB. */
    private fun readHead(): String? {
        val b = StringBuilder()
        while (b.length < 32 * 1024) {
            val c = input.read()
            if (c < 0) return null
            b.append(c.toChar())
            if (b.endsWith("\r\n\r\n")) return b.substring(0, b.length - 4)
            if (b.endsWith("\n\n")) return b.substring(0, b.length - 2).replace("\n", "\r\n")
        }
        return null
    }

    private fun authorized(headers: List<String>): Boolean {
        if (user.isBlank()) return true
        val v = headers.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
            ?.substringAfter(':')?.trim() ?: return false
        if (!v.startsWith("Basic ", ignoreCase = true)) return false
        val dec = runCatching { String(Base64.getDecoder().decode(v.substring(6).trim()), Charsets.UTF_8) }
            .getOrNull() ?: return false
        val u = dec.substringBefore(':')
        val p = dec.substringAfter(':', "")
        return Socks5Session.constantTimeEquals(u, user) and Socks5Session.constantTimeEquals(p, pass)
    }

    private fun connectTunnel(target: String) {
        val (host, port) = splitHostPort(target, 443) ?: return status(400, "Bad Request")
        val addr = target(host) ?: return
        if (handOff?.invoke(addr, port) == true) {
            handedOff = true
            return
        }
        val remote = try {
            connect(addr.hostAddress!!, port)
        } catch (_: Exception) {
            return status(502, "Bad Gateway")
        }
        remote.use { r ->
            output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            output.flush()
            Socks5Session.relay(input, output, r, pool, shutdownClientOutput)
        }
    }

    private fun forward(method: String, url: String, version: String, headers: List<String>) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || !uri.scheme.equals("http", ignoreCase = true) || uri.host == null) {
            return status(400, "Bad Request")
        }
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val addr = target(uri.host) ?: return
        val remote = try {
            connect(addr.hostAddress!!, port)
        } catch (_: Exception) {
            return status(502, "Bad Gateway")
        }
        remote.use { r ->
            val out = StringBuilder("$method $path $version\r\n")
            var host = false
            for (h in headers) {
                val name = h.substringBefore(':').trim()
                if (name.startsWith("Proxy-", ignoreCase = true) ||
                    name.equals("Connection", ignoreCase = true) ||
                    name.equals("Keep-Alive", ignoreCase = true)) continue
                if (name.equals("Host", ignoreCase = true)) host = true
                out.append(h).append("\r\n")
            }
            if (!host) out.append("Host: ${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}\r\n")
            out.append("Connection: close\r\n\r\n")
            r.getOutputStream().write(out.toString().toByteArray(Charsets.ISO_8859_1))
            Socks5Session.relay(input, output, r, pool, shutdownClientOutput)
        }
    }

    /** The resolved destination; null = refused, and the client has its answer. */
    private fun target(host: String): InetAddress? = try {
        resolve(host)
    } catch (e: Exception) {
        if (e is BlockedTargetException) status(403, "Forbidden") else status(502, "Bad Gateway")
        null
    }

    private fun status(code: Int, text: String) {
        output.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        output.flush()
    }

    companion object {
        /** "host:port" or "[v6]:port"; null if malformed. */
        fun splitHostPort(s: String, defPort: Int): Pair<String, Int>? {
            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                if (end < 0) return null
                val port = s.substring(end + 1).removePrefix(":").ifEmpty { "$defPort" }.toIntOrNull() ?: return null
                return s.substring(1, end) to port
            }
            val i = s.lastIndexOf(':')
            if (i < 0) return s to defPort
            val port = s.substring(i + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return s.substring(0, i).takeIf { it.isNotEmpty() }?.let { it to port }
        }
    }
}
