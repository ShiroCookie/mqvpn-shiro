// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.proxy

import android.net.ConnectivityManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SOCKS5 proxy for devices on this phone's hotspot / USB / Bluetooth
 * tethering, running inside the VPN app while the tunnel is up.
 *
 * - Listens only on tethering addresses (re-scanned every few seconds), never
 *   on a network the phone itself uses (Wi-Fi it joined, cellular, the VPN).
 * - The listening and accepted sockets are [VpnService.protect]ed, so the
 *   replies to the tethered device bypass the VPN; the outbound connections
 *   are ordinary sockets and therefore go through the tunnel (TCP boost).
 */
class SocksServer(
    private val vpn: VpnService,
    private val port: Int,
    private val user: String,
    private val pass: String,
    /**
     * Native stream lane (mqvpn C core): takes a detached client fd plus the
     * resolved destination and relays it without the TUN; gives the fd back
     * through the callback when it cannot. Null = every CONNECT is relayed
     * here (outbound socket through the VPN).
     */
    /** Native lane; http = answer like an HTTP proxy (CONNECT) instead of SOCKS5. */
    private val fastLane: ((fd: Int, ip: ByteArray, port: Int, http: Boolean, onRejected: (Int) -> Unit) -> Unit)? = null,
    /** Drop proxied UDP to 443 so QUIC falls back to TCP (the fast lane). */
    private val blockQuic: Boolean = false,
    /** SOCKS UDP associations relayed by the C core (null = Kotlin relay). */
    private val nativeUdp: NativeUdp? = null,
) {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "socks").apply { isDaemon = true } }
    private val scanner: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "socks-scan").apply { isDaemon = true }
    }
    private val listeners = ConcurrentHashMap<String, Listener>()
    /** Client sockets held here (not the ones the native lane owns). */
    private val clients = HashSet<Client>()
    private val laneTotal = AtomicInteger()

    /** "a.b.c.d:port" of every address currently listened on. */
    val addresses: List<String> get() = listeners.keys.sorted().map { "$it:$port" }
    val activeSessions: Int get() = synchronized(clients) { clients.size }
    /** CONNECTs handed to the native stream lane since start. */
    val laneConnections: Int get() = laneTotal.get()
    private val httpTotal = AtomicInteger()
    /** Connections that spoke HTTP proxy instead of SOCKS5. */
    val httpConnections: Int get() = httpTotal.get()

    fun start() {
        scanner.scheduleWithFixedDelay({ runCatching { rescan() } }, 0, 4, TimeUnit.SECONDS)
    }

    fun stop() {
        scanner.shutdownNow()
        // blocked reads ignore the interrupt of shutdownNow()
        synchronized(clients) {
            stopped = true
            clients.toList()
        }.forEach { it.shutdown() }
        listeners.values.forEach { it.close() }
        listeners.clear()
        pool.shutdownNow()
    }

    private var stopped = false

    /** One client socket; [shutdown] ends its session from any thread, [release] closes the fd. */
    private inner class Client(val fd: FileDescriptor) {
        private var closed = false
        private var limit: ScheduledFuture<*>? = null

        /** False = no room or stopped: the caller closes the fd. */
        fun register(): Boolean = synchronized(clients) { !stopped && clients.size < MAX_CLIENTS && clients.add(this) }

        /** Login and request must be there in time, or silent clients pile up. */
        fun startLimit() = synchronized(this) {
            limit = scanner.schedule({ synchronized(this) { if (limit != null) shutdown() } }, LOGIN_LIMIT_S, TimeUnit.SECONDS)
        }

        /** Cancelled under the lock [shutdown] takes: the socket may go to the native lane next. */
        fun endLimit() = synchronized(this) {
            limit?.cancel(false)
            limit = null
        }

        fun shutdown() = synchronized(this) {
            if (!closed) runCatching { Os.shutdown(fd, OsConstants.SHUT_RDWR) }
        }

        fun close() = release { Os.close(fd) }

        fun release(closeFd: () -> Unit) {
            synchronized(clients) { clients.remove(this) }
            synchronized(this) {
                endLimit()
                if (!closed) runCatching(closeFd)
                closed = true
            }
        }
    }

    private fun rescan() {
        val want = tetherAddresses()
        for ((ip, l) in listeners) if (ip !in want.keys) {
            l.close()
            listeners.remove(ip)
            Log.i(TAG, "stopped listening on $ip:$port")
        }
        for ((ip, addr) in want) if (!listeners.containsKey(ip)) {
            try {
                listeners[ip] = Listener(addr)
                Log.i(TAG, "listening on $ip:$port")
            } catch (e: Exception) {
                Log.w(TAG, "listen on $ip:$port: ${e.message}")
            }
        }
    }

    /** IPv4 addresses of interfaces that are not a network this phone uses. */
    private fun tetherAddresses(): Map<String, Inet4Address> {
        val cm = vpn.getSystemService(ConnectivityManager::class.java)
        val own = HashSet<String>()
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val lp = cm.getLinkProperties(n) ?: continue
            val caps = cm.getNetworkCapabilities(n)
            if (caps != null && caps.hasCapability(NET_CAPABILITY_LOCAL_NETWORK)) continue // hotspot on Android 15+
            lp.interfaceName?.let { own += it }
        }
        val out = HashMap<String, Inet4Address>()
        for (ni in NetworkInterface.getNetworkInterfaces() ?: return out) {
            val name = ni.name
            if (!ni.isUp || ni.isLoopback || name in own || SKIP.any { name.startsWith(it) }) continue
            for (a in ni.inetAddresses) {
                if (a is Inet4Address && a.isSiteLocalAddress) out[a.hostAddress!!] = a
            }
        }
        return out
    }

    private fun protectFd(fd: FileDescriptor) {
        ParcelFileDescriptor.dup(fd).use { if (!vpn.protect(it.fd)) Log.w(TAG, "protect failed") }
    }

    private inner class Listener(private val addr: Inet4Address) {
        private val fd: FileDescriptor = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        private val closed = AtomicBoolean(false)

        init {
            try {
                protectFd(fd)
                Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1)
                Os.bind(fd, addr, port)
                Os.listen(fd, 64)
            } catch (e: Exception) {
                runCatching { Os.close(fd) }
                throw e
            }
            pool.submit(::acceptLoop)
        }

        private fun acceptLoop() {
            while (!closed.get()) {
                val peer = InetSocketAddress(0)
                val cfd = try {
                    Os.accept(fd, peer)
                } catch (e: Exception) {
                    if (closed.get()) return
                    Log.w(TAG, "accept: ${e.message}")
                    Thread.sleep(200)
                    continue
                }
                val clientIp = (peerAddress(cfd) ?: addr)
                val client = Client(cfd)
                if (!client.register() || runCatching { pool.submit { serve(client, clientIp) } }.isFailure) client.close()
            }
        }

        private fun serve(client: Client, clientIp: InetAddress) {
            val cfd = client.fd
            try {
                client.startLimit()
                protectFd(cfd)
                runCatching { Os.setsockoptInt(cfd, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, 1) }
                // SOCKS5 starts with 0x05; anything else is an HTTP proxy request
                val inp = java.io.PushbackInputStream(FileInputStream(cfd), 1)
                val first = inp.read()
                if (first < 0) return
                inp.unread(first)
                fun lane(http: Boolean) = fastLane?.let { lane ->
                    { a: InetAddress, p: Int ->
                        // the native side gets its own descriptor; ours is closed below as usual
                        val dupFd = ParcelFileDescriptor.dup(cfd).detachFd()
                        laneTotal.incrementAndGet()
                        lane(dupFd, a.address, p, http) { back ->
                            if (runCatching { pool.submit { fallback(back, a, p, http) } }.isFailure) {
                                runCatching { ParcelFileDescriptor.adoptFd(back).close() }
                            }
                        }
                        true
                    }
                }
                if (first != Socks5Session.VER) {
                    httpTotal.incrementAndGet()
                    HttpProxySession(
                        inp, FileOutputStream(cfd), user, pass,
                        connect = ::connectOut, pool = pool,
                        shutdownClientOutput = { Os.shutdown(cfd, OsConstants.SHUT_WR) },
                        handOff = lane(http = true),
                        onRequest = { client.endLimit() },
                    ).run()
                    return
                }
                Socks5Session(
                    inp, FileOutputStream(cfd), user, pass,
                    connect = ::connectOut,
                    udpAssociate = { ip ->
                        UdpRelay(addr, ip, { ds ->
                            ParcelFileDescriptor.fromDatagramSocket(ds).use { pfd -> vpn.protect(pfd.fd) }
                        }, pool, blockedPorts = if (blockQuic) setOf(443) else emptySet(), nativeUdp = nativeUdp)
                    },
                    clientIp = clientIp,
                    pool = pool,
                    shutdownClientOutput = { Os.shutdown(cfd, OsConstants.SHUT_WR) },
                    handOff = lane(http = false),
                    onRequest = { client.endLimit() },
                ).run()
            } catch (e: Exception) {
                Log.d(TAG, "session: ${e.message}")
            } finally {
                client.close()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { Os.shutdown(fd, OsConstants.SHUT_RDWR) } // wakes accept()
            runCatching { Os.close(fd) }
        }
    }

    /** The native lane refused (no tunnel / TCP boost off): relay here instead. */
    private fun fallback(fd: Int, addr: InetAddress, port: Int, http: Boolean = false) {
        val pfd = ParcelFileDescriptor.adoptFd(fd)
        val cfd = pfd.fileDescriptor
        val client = Client(cfd)
        if (!client.register()) {
            runCatching { pfd.close() }
            return
        }
        try {
            val inp = FileInputStream(cfd)
            val out = FileOutputStream(cfd)
            val remote = try {
                connectOut(addr.hostAddress!!, port)
            } catch (e: Exception) {
                out.write(if (http) "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()
                          else Socks5Session.replyBytes(Socks5Session.replyFor(e)))
                return
            }
            remote.use { r ->
                out.write(if (http) "HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()
                          else Socks5Session.replyBytes(Socks5Session.REP_OK))
                Socks5Session.relay(inp, out, r, pool) { Os.shutdown(cfd, OsConstants.SHUT_WR) }
            }
        } catch (e: Exception) {
            Log.d(TAG, "fallback: ${e.message}")
        } finally {
            client.release { pfd.close() }
        }
    }

    private fun peerAddress(fd: FileDescriptor): InetAddress? =
        (runCatching { Os.getpeername(fd) }.getOrNull() as? InetSocketAddress)?.address

    /** Outbound: an ordinary socket, so it goes through the VPN. */
    private fun connectOut(host: String, port: Int): Socket =
        Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        }

    companion object {
        private const val TAG = "SocksServer"
        private const val MAX_CLIENTS = 256
        private const val LOGIN_LIMIT_S = 15L
        private const val CONNECT_TIMEOUT_MS = 10_000
        /** NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK (API 35). */
        private const val NET_CAPABILITY_LOCAL_NETWORK = 36
        private val SKIP = listOf("tun", "rmnet", "v4-", "dummy", "ifb", "ccmni", "lo", "sit", "ip6", "p2p", "ipsec", "seth")
    }
}
