// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTestTest {
    private fun server(serve: (Socket) -> Unit) = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { l ->
        thread(isDaemon = true) {
            runCatching { while (true) l.accept().let { s -> thread(isDaemon = true) { runCatching { serve(s) } } } }
        }
    }

    private fun measure(up: Boolean, stopped: () -> Boolean = { false }, serve: (Socket) -> Unit): Long? =
        server(serve).use { SpeedTest("127.0.0.1", it.localPort, it.localPort, streams = 2).measure(up, 200, 600, stopped) }

    @Test
    fun downloadCountsWhatArrives() {
        // 10 kB every 10 ms on each of two connections: 16 Mbit/s at most
        val bps = measure(up = false) { s -> while (true) { s.getOutputStream().write(ByteArray(10_000)); Thread.sleep(10) } }!!
        assertTrue("$bps", bps in 4_000_000..17_000_000)
    }

    @Test
    fun uploadBelievesOnlyTheServer() {
        // the server takes everything but reports 1 MB more every 100 ms
        val bps = measure(up = true) { s ->
            thread(isDaemon = true) { runCatching { val b = ByteArray(65536); while (s.getInputStream().read(b) >= 0) Unit } }
            val out = DataOutputStream(s.getOutputStream())
            var n = 0L
            while (true) { n += 1_000_000; out.writeLong(n); Thread.sleep(100) }
        }!!
        assertTrue("$bps", bps in 80_000_000..190_000_000)
    }

    @Test
    fun aServerWithoutTheTestGivesNothing() {
        assertNull(measure(up = false) { it.close() })
    }

    @Test
    fun stoppingEndsItAtOnce() {
        val t = System.nanoTime()
        measure(up = false, stopped = { true }) { s -> while (true) s.getOutputStream().write(ByteArray(10_000)) }
        assertTrue(System.nanoTime() - t < 500_000_000)
    }

    @Test
    fun resultReadsLikeTheOtherFigures() {
        assertEquals("Wi-Fi alone: down 300, up - Mbps", SpeedResult("Wi-Fi alone", 300_000_000, null).text())
    }
}
