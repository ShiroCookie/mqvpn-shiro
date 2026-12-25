// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Looper
import android.os.Process
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

data class TunnelStats(val rx: Long, val tx: Long, val handshakeMs: Long)

/** The one WireGuard tunnel (GoBackend). Changes run one after the other on [worker]. */
class Vpn private constructor(private val ctx: Context) {
    private val backend = GoBackend(ctx)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)

    /** Called on the main thread when Android or another VPN app ended the tunnel. */
    var onKilled: () -> Unit = {}

    private val tunnel = object : Tunnel {
        override fun getName() = "mqvpn"
        override fun onStateChange(newState: Tunnel.State) {
            // our own changes run on the worker; on the main thread it is the
            // library's VpnService being destroyed under a running tunnel (onRevoke)
            if (newState == Tunnel.State.DOWN && Looper.myLooper() == Looper.getMainLooper()) onKilled()
        }
    }

    suspend fun down() = withContext(worker) { downBlocking() }

    private fun downBlocking() {
        if (backend.getState(tunnel) != Tunnel.State.UP) return
        backend.setState(tunnel, Tunnel.State.DOWN, null)
        // The library stops its service asynchronously. A tunnel started before that is
        // through would be torn down together with the old service.
        repeat(60) {
            if (!serviceAlive()) return
            Thread.sleep(50)
        }
    }

    private fun serviceAlive() = try {
        backend.isAlwaysOn // throws while there is no service
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: NoSuchMethodError) {
        true // Android < 10: service there, but without that call
    }

    /** Null = up, otherwise why not. */
    private suspend fun up(c: Config): Probe? = withContext(worker) {
        try {
            downBlocking()
            backend.setState(tunnel, Tunnel.State.UP, c)
            null
        } catch (e: BackendException) {
            if (e.reason == BackendException.Reason.VPN_NOT_AUTHORIZED) Probe.NO_CONSENT else Probe.NOBODY
        } catch (_: Exception) {
            Probe.NOBODY
        }
    }

    /** Does the phone answer at the probe config's endpoint? Leaves the probe tunnel up. */
    suspend fun probe(c: Config, takeOver: Boolean): Probe {
        // Before anything else: bringing a tunnel up would end the other app's VPN.
        if (!takeOver && otherVpnActive()) return Probe.OTHER_VPN
        up(c)?.let { return it }
        return withContext(Dispatchers.IO) {
            val poke = DatagramPacket(ByteArray(1), 1, InetAddress.getByName(PhoneConfig.PHONE_IP), 9)
            DatagramSocket().use { s ->
                // 6.5 s: WireGuard repeats a lost handshake after 5 s. The packet is sent more
                // than once because Android routes into a new VPN only some time after it is up.
                repeat(26) {
                    runCatching { s.send(poke) }
                    delay(250)
                    if ((stats()?.handshakeMs ?: 0) > 0) return@withContext Probe.PHONE
                }
            }
            Probe.NOBODY
        }
    }

    suspend fun full(c: Config): Boolean = up(c) == null

    /** Null = no tunnel. */
    fun stats(): TunnelStats? {
        if (backend.getState(tunnel) != Tunnel.State.UP) return null
        val s = backend.getStatistics(tunnel)
        return TunnelStats(s.totalRx(), s.totalTx(), s.peers().maxOfOrNull { s.peer(it)?.latestHandshakeEpochMillis() ?: 0 } ?: 0)
    }

    /** Ping to the phone through the tunnel in ms, null = no answer. */
    suspend fun ping(timeoutMs: Int): Double? = withContext(Dispatchers.IO) {
        val t = System.nanoTime()
        val ok = runCatching { InetAddress.getByName(PhoneConfig.PHONE_IP).isReachable(timeoutMs) }.getOrDefault(false)
        if (ok) (System.nanoTime() - t) / 1e6 else null
    }

    /** The phone's connections, asked through the tunnel; null = no answer. */
    suspend fun phoneLines(): List<PhoneLine>? = withContext(Dispatchers.IO) {
        runCatching {
            DatagramSocket().use { s ->
                s.soTimeout = 1000
                val ask = PhoneLines.ASK.toByteArray()
                s.connect(InetAddress.getByName(PhoneConfig.PHONE_IP), PhoneLines.PORT) // only its answers
                s.send(DatagramPacket(ask, ask.size))
                val p = DatagramPacket(ByteArray(2048), 2048)
                s.receive(p)
                PhoneLines.parse(String(p.data, 0, p.length))
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION") // allNetworks: a one-time look, as in the phone app
    private fun otherVpnActive() = cm.allNetworks.any {
        val caps = cm.getNetworkCapabilities(it)
        caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            // our own, not quite gone yet
            !(Build.VERSION.SDK_INT >= 30 && caps.ownerUid == Process.myUid())
    }

    companion object {
        private var instance: Vpn? = null

        /** Main thread only. */
        fun get(ctx: Context) = instance ?: Vpn(ctx.applicationContext).also { instance = it }
    }
}
