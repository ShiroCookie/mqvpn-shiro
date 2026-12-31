// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import com.mqvpn.app.ui.fmtMbps
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.concurrent.thread

/**
 * Speed to the mqvpn server and back, with the test built into the server (TCP_SPEEDTEST_* in
 * src/hybrid/tcp_egress.h). Plain connections that take the way through the tunnel every other
 * app's take. Blocks; runs only while [measure] does.
 */
class SpeedTest(
    private val ip: String = "240.0.0.1",
    private val downPort: Int = 48101,
    private val upPort: Int = 48102,
    private val streams: Int = 8,
) {
    /**
     * Bits per second over [measureMs] after [warmupMs]; null = nothing arrived, so the server
     * does not offer the test. Uploads count what the server says it got. [stopped]: end early
     * with what there is.
     */
    fun measure(up: Boolean, warmupMs: Long, measureMs: Long, stopped: () -> Boolean = { false }): Long? {
        val got = AtomicLongArray(streams)
        val sockets = List(streams) { Socket() }
        val threads = sockets.mapIndexed { i, s ->
            thread(name = "speedtest-$i") {
                runCatching {
                    s.connect(InetSocketAddress(ip, if (up) upPort else downPort), CONNECT_MS)
                    if (up) {
                        thread(name = "speedtest-up-$i") { runCatching { send(s) } }
                        count(s.getInputStream()) { got.set(i, it) }
                    } else {
                        receive(s.getInputStream()) { got.addAndGet(i, it.toLong()) }
                    }
                }
            }
        }
        fun total() = (0 until streams).sumOf(got::get)
        try {
            pause(warmupMs, stopped)
            val bytes = total()
            val t = System.nanoTime()
            pause(measureMs, stopped)
            val ms = (System.nanoTime() - t) / 1_000_000
            return if (total() == 0L || ms <= 0) null else (total() - bytes) * 8000 / ms
        } finally {
            // ends the threads too, wherever they are
            sockets.forEach { runCatching { it.close() } }
            threads.forEach { it.join(1_000) }
        }
    }

    private fun send(s: Socket) {
        val block = ByteArray(BLOCK)
        while (true) s.getOutputStream().write(block)
    }

    private fun receive(input: InputStream, got: (Int) -> Unit) {
        val block = ByteArray(BLOCK)
        while (true) got(input.read(block).also { if (it < 0) return })
    }

    /** The server's running count, 8 bytes each. */
    private fun count(input: InputStream, got: (Long) -> Unit) {
        val data = DataInputStream(input)
        while (true) got(data.readLong())
    }

    private fun pause(ms: Long, stopped: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!stopped()) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            Thread.sleep(minOf(left, 100))
        }
    }

    private companion object {
        const val CONNECT_MS = 4_000
        const val BLOCK = 256 * 1024
    }
}

/** One round, over [lines]; a null speed was not measured. */
data class SpeedResult(val lines: String, val downBps: Long?, val upBps: Long?) {
    fun text() = "$lines: down ${downBps?.let(::fmtMbps) ?: "-"}, up ${upBps?.let(::fmtMbps) ?: "-"} Mbps"
}
