// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Parcelize
@Serializable
data class MqvpnConfig(
    /**
     * Bare host: a DNS name or an IP literal, no brackets, characters
     * 0x21-0x7E only, at most 253 characters after one trailing dot is
     * stripped. No trailing dot on a literal (enforced by the verifier, not
     * here). Anything the verifier rejects fails the TLS handshake as
     * "invalid host"; [hostIdentifierError] catches the structural cases up
     * front.
     */
    val serverAddress: String,
    val serverPort: Int = 443,
    /** Same rules as [serverAddress]; when set it is both the SNI and the name the certificate must match. */
    val tlsServerName: String? = null,
    val authKey: String,
    /**
     * Skip server certificate verification (self-signed test servers only).
     * With `false` the certificate is verified against the device CA store and
     * the app's network security config, and must match [tlsServerName] (or
     * [serverAddress]). With `true` the library logs
     * "insecure=1 overrides the configured certificate verifier" once at
     * client creation: expected, it means verification is off.
     */
    val insecure: Boolean = false,
    val multipathEnabled: Boolean = true,
    val scheduler: Scheduler = Scheduler.MIN_RTT,
    /** Ask the server to use [scheduler] for this connection (it may refuse). */
    val requestServerScheduler: Boolean = false,
    /** Congestion control for what this client sends; the server keeps its own for downloads. */
    val cc: CongestionControl = CongestionControl.BBR2,
    /**
     * Minimum level of the library's log lines: this tunnel's own lines,
     * delivered to `MqvpnVpnService.onLog`, and the lines the library writes
     * process-wide, such as the UDP transport's and the reactor's, to logcat
     * under the tag `mqvpn`. The process-wide threshold is set when a tunnel is
     * created, so the tunnel created last decides it.
     */
    val logLevel: LogLevel = LogLevel.INFO,
    val reconnect: Boolean = true,
    val reconnectIntervalSec: Int = 5,
    val killSwitch: Boolean = false,
    val dnsServers: List<String> = DEFAULT_DNS,
    val reorderEnabled: Boolean = false,
    val reorderProfile: ReorderProfile = ReorderProfile.CELLULAR_BOND,
    val reorderPorts: List<Int> = emptyList(),
    /** Send each UDP packet over every path at once (uplink). */
    val redundantEnabled: Boolean = false,
    /** Destination ports to duplicate; empty = all UDP. */
    val redundantPorts: List<Int> = emptyList(),
    val hybridEnabled: Boolean = false,
    val hybridTcpMode: HybridTcpMode = HybridTcpMode.AUTO,
    /**
     * Use a Bluetooth-tethered network as a path, and keep it connected next
     * to the others. With `false` a Bluetooth network is never a path, even
     * when Android connects it on its own.
     */
    val bluetoothPathEnabled: Boolean = false,
    /**
     * Largest IP packet the network carries (1280-9000), to size QUIC packets
     * for; 0 = the default packet size. With [pmtud] it is the upper limit.
     */
    val pathMtu: Int = 0,
    /**
     * Discover the path MTU: packets start at a size every path carries and
     * grow while larger probes get through, and go back down if the path
     * gets smaller. The server must enable it too. Android sets the TUN MTU
     * once, when the tunnel comes up, and keeps that value: normally 1280
     * with this on (less on an IPv4-only tunnel over a path that carries
     * less), below the roughly 1382 it gets with this off. The tunnel
     * survives a path that gets smaller, but uploads do not use a larger
     * discovered size.
     */
    val pmtud: Boolean = false,
    // Appended fields only below this line: callers may construct positionally.
    /** Use Wi-Fi networks as paths. Fixed when the tunnel starts. */
    val wifiPathEnabled: Boolean = true,
    /** Use cellular networks as paths. Fixed when the tunnel starts. */
    val cellularPathEnabled: Boolean = true,
    /** Use Ethernet networks as paths. Fixed when the tunnel starts. */
    val ethernetPathEnabled: Boolean = true,
    /**
     * Wi-Fi networks join as backup paths under [Scheduler.FAILOVER], used
     * only while no other path works. Fixed when the tunnel starts.
     */
    val wifiPathBackup: Boolean = false,
    /** Cellular networks are backups; see [wifiPathBackup]. */
    val cellularPathBackup: Boolean = true,
    /** Ethernet networks are backups; see [wifiPathBackup]. */
    val ethernetPathBackup: Boolean = false,
    /** Bluetooth networks are backups; see [wifiPathBackup]. */
    val bluetoothPathBackup: Boolean = false,
    /**
     * Experimental: read the TUN in the native reactor, in the same poll() as
     * the path sockets, instead of the Kotlin reader -> channel -> engine
     * thread -> JNI copy per packet; the engine loop then also skips its 1 ms
     * minimum wait when a timer is already due. Fixed when the tunnel starts.
     */
    val nativeTunPath: Boolean = false,
    /**
     * Experimental: send ACK-only packets on the lowest-RTT path instead of the
     * path the data arrived on (libmqvpn ack_any_path), e.g. to keep a weak
     * cellular uplink out of the ACK loop. Fixed when the tunnel starts.
     */
    val ackOnFastestPath: Boolean = false,
    /**
     * Experimental (needs [nativeTunPath]): the engine loop itself runs in C
     * (reactor run): tick, interest and wait repeat natively with microsecond
     * waits, so sub-millisecond pacing/ACK wakes are not rounded up to 1 ms
     * and no JNI call or allocation happens per round. Kotlin only gets the
     * loop back for queued calls, stats samples and bad fds.
     */
    val nativeEngineLoop: Boolean = false,
    /**
     * Park a connection that turns clearly worse than the others (RTT far
     * above them, or nothing arriving while they carry traffic), e.g. hotel
     * Wi-Fi under evening load: it is closed and retried after 10-60 s, in
     * both directions, without server support. Never parks the last good one.
     */
    val pathHealth: Boolean = false,
    /**
     * Battery: while the screen is off and the link has been idle for 30 s,
     * mobile data (cellular paths) sleeps as long as another connection
     * works, so keep-alives stop waking its radio. It comes back at once on
     * screen-on, traffic (~0.5 Mbit/s) or trouble on the other connection.
     */
    val idleSleep: Boolean = false,
    /**
     * Send small packets of low-rate UDP flows (voice, call signalling, DNS)
     * on every connection, so a loss or delay spike on one does not hit them.
     * Upload direction; receivers drop the duplicates.
     */
    val smallUdpCopies: Boolean = false,
    /**
     * Talk IPv6 to the server on networks that reach it natively (an AAAA
     * record, no NAT64), IPv4 elsewhere – per path. Needs the server to listen
     * dual-stack (Listen = [::]:port); a path that gets no answer over IPv6
     * falls back to IPv4 after 6 s.
     */
    val ipv6Transport: Boolean = false,
    /**
     * Experimental: run the engine thread at audio priority (-16) so it wakes
     * faster and stays on fast cores; may cost some battery.
     */
    val engineHighPriority: Boolean = false,
    /**
     * Pin of the server's public key (43 base64url characters, as in an mqvpn:// link).
     * When set, the server is accepted only if its certificate key matches; the CA
     * store and the certificate's names are not consulted. Cannot be combined with [insecure].
     */
    val serverPin: String? = null,
    /**
     * Networks ("a.b.c.d/n" or IPv6) kept out of the VPN (Android 13+, ignored
     * before), e.g. the hotspot subnet so tethered devices can reach apps on the
     * phone such as a proxy. The tunnel's own subnet always stays in the VPN.
     */
    val excludedRoutes: List<String> = emptyList(),
    /**
     * Apps (package names) that bypass the VPN and use the phone's own network
     * directly, e.g. Android Auto. Applied by the app's VpnService.Builder
     * (addDisallowedApplication); unknown packages are skipped.
     */
    val excludedApps: List<String> = emptyList(),
    /**
     * Wi-Fi login pages (hotel/train hotspots): the system's captive-portal sign-in
     * app bypasses the VPN, so the login works while the tunnel keeps running over
     * the other networks; the app also notifies when a Wi-Fi needs a login.
     */
    val wifiLoginBypass: Boolean = true,
    /**
     * App feature carried to the VPN service: a SOCKS5 proxy for tethered
     * devices on this port (0 = off), with username/password.
     */
    val socksPort: Int = 0,
    val socksUser: String = "",
    val socksPass: String = "",
    /**
     * Drop proxied UDP to port 443 (QUIC / HTTP/3): browsers and apps then
     * fall back to TCP, which takes the native stream lane instead of the
     * per-datagram Kotlin UDP relay.
     */
    val socksBlockQuic: Boolean = false,
    /**
     * App feature carried to the VPN service: WireGuard gateway for hotspot
     * devices on this UDP port (0 = off). [wgPrivateKey]: the gateway's key,
     * [wgPeers]: the devices' public keys (base64), device i = 10.66.66.(2+i).
     */
    val wgPort: Int = 0,
    val wgPrivateKey: String = "",
    val wgPeers: List<String> = emptyList(),
) : Parcelable {

    @Serializable
    enum class Scheduler(val native: Int) {
        MIN_RTT(0),
        WLB(1),
        BACKUP_FEC(2),
        WLB_UDP_PIN(3),

        /** One path carries the traffic; networks marked as backups (cellular by default) are used only while no other path works. */
        FAILOVER(4),
    }

    @Serializable
    enum class CongestionControl(val native: Int) {
        BBR2(0),
        BBR(1),
        CUBIC(2),
    }

    @Serializable
    enum class LogLevel(val native: Int) {
        DEBUG(0),
        INFO(1),
        WARN(2),
        ERROR(3),
    }

    @Serializable
    enum class ReorderProfile(val native: Int) {
        CELLULAR_BOND(3),   // preset: wait=50ms cap=1024
        FIBER_LTE(4),       // preset: wait=50ms cap=2048
    }

    @Serializable
    enum class HybridTcpMode(val native: Int) {
        STREAM(0),   // always use the TCP stream lane
        RAW(1),      // never (bypass the lane)
        AUTO(2),     // per-flow decision at SYN time (default)
    }

    private fun bareHostError(label: String, v: String): String? {
        if (v.isEmpty()) return "$label must not be empty"
        if (v.any { it.code !in 0x21..0x7E }) return "$label must be printable ASCII without spaces"
        if ('[' in v || ']' in v) return "$label must be a bare host without brackets"
        val stripped = if (v.endsWith('.')) v.dropLast(1) else v
        if (stripped.length > 253) return "$label is longer than 253 characters"
        return null
    }

    /**
     * Cheap pre-flight subset of the certificate verifier's host grammar (the
     * full grammar lives in sdk-native and is not reachable from here). Null
     * when both fields are non-empty, contain only characters 0x21-0x7E (no
     * spaces), have no brackets, and are at most 253 characters after one
     * trailing dot; null does not guarantee the verifier accepts the name.
     */
    fun hostIdentifierError(): String? =
        bareHostError("serverAddress", serverAddress) ?: tlsServerName?.let { bareHostError("tlsServerName", it) }

    fun toJson(): String = Json.encodeToString(serializer(), this)

    companion object {
        /** DNS servers when none are configured. */
        val DEFAULT_DNS: List<String> = listOf("8.8.8.8", "1.1.1.1")

        fun fromJson(json: String): MqvpnConfig =
            Json.decodeFromString(serializer(), json)
    }
}
