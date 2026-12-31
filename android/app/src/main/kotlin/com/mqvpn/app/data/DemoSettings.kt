// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.data

import com.mqvpn.sdk.core.model.MqvpnConfig
import com.mqvpn.sdk.core.model.MqvpnLink
import com.mqvpn.sdk.network.PathType

/** Persisted settings of the demo app. No Android imports, so defaults and validation are JVM-testable. */
data class DemoSettings(
    val serverAddress: String = "",
    val serverPort: Int = 443,
    val tlsServerName: String = "",
    val authKey: String = "",
    val insecure: Boolean = false,
    val killSwitch: Boolean = false,
    val reorderEnabled: Boolean = false,
    val reorderProfile: String = MqvpnConfig.ReorderProfile.CELLULAR_BOND.name,
    val reorderPorts: String = "443",
    val redundantEnabled: Boolean = false,
    val redundantPorts: String = "",
    val hybridEnabled: Boolean = false,
    val hybridTcpMode: String = MqvpnConfig.HybridTcpMode.AUTO.name,
    val bluetoothPathEnabled: Boolean = false,
    val pathWifi: Boolean = true,
    val pathCellular: Boolean = true,
    val pathEthernet: Boolean = true,
    val autoReconnect: Boolean = true,
    val scheduler: String = SchedulerChoice.DEFAULT.name,
    /**
     * [PathType] names of the connection types that are backups while the
     * split is Backup; kept under the other splits. Stored as written, so
     * renaming a PathType needs a migration.
     */
    val backupPaths: Set<String> = setOf(PathType.CELLULAR.name),
    /** No effect since upstream #634 (the reactor always reads the TUN); kept for stored settings. */
    val nativeTunPath: Boolean = false,
    /** No effect any more (slower in every test, switch removed); kept for stored settings. */
    val ackOnFastestPath: Boolean = false,
    /** Experimental: engine loop in C (MqvpnConfig.nativeEngineLoop). */
    val nativeEngineLoop: Boolean = false,
    /** Experimental: engine thread at audio priority (MqvpnConfig.engineHighPriority). */
    val engineHighPriority: Boolean = false,
    /** Hotspot proxy: drop UDP 443 so QUIC falls back to TCP (MqvpnConfig.socksBlockQuic). */
    val socksBlockQuic: Boolean = false,
    /** Park a connection that misbehaves (MqvpnConfig.pathHealth). */
    val pathHealth: Boolean = true,
    /** Battery: mobile data sleeps while the screen is off and the link idle (MqvpnConfig.idleSleep). */
    val idleSleep: Boolean = true,
    /** Small call/DNS packets on every connection (MqvpnConfig.smallUdpCopies). */
    val smallUdpCopies: Boolean = true,
    /** IPv6 to the server where a network has it natively (MqvpnConfig.ipv6Transport). */
    val ipv6Transport: Boolean = false,
    /** Wi-Fi login (captive portal) sign-in app bypasses the VPN (MqvpnConfig.wifiLoginBypass). */
    val wifiLoginBypass: Boolean = true,
    /** During a session: apply setting changes on their own (reconnect) a moment after the last edit. */
    val autoApply: Boolean = true,
    /** Pin of the server's public key from a connection link; "" = none. Never set together with [insecure]. */
    val serverPin: String = "",
    /** Largest packet the networks carry (MqvpnConfig.pathMtu); 0 = automatic (default size). */
    val pathMtu: Int = 0,
    /** Networks that bypass the VPN (comma separated CIDRs), e.g. the hotspot subnet. */
    val excludedRoutes: String = "",
    /** Apps that bypass the VPN: package names, comma separated. */
    val excludedApps: String = "",
    /** WireGuard gateway for hotspot devices (stock WireGuard app on a tablet). */
    val wgEnabled: Boolean = false,
    val wgPort: Int = 51820,
    /** Gateway key pair, base64; created when the first device is added. */
    val wgKey: String = "",
    val wgPub: String = "",
    /** Devices: "name|privateKey|publicKey" entries separated by ';'. */
    val wgDevices: String = "",
    /** SOCKS5/HTTP proxy for hotspot / USB tethered devices while the tunnel is up. */
    val socksEnabled: Boolean = false,
    val socksPort: Int = 1080,
    val socksUser: String = "",
    val socksPass: String = "",
    /** Find the packet size each connection carries; the server must enable it too. */
    val pmtud: Boolean = false,
    /** Keep the speed up to 10 % packet loss, in both directions (the server from 1.7.2 on takes it over). */
    val lossTolerant: Boolean = true,
    /** Experimental: BBR3 instead of BBR2, in both directions (the server from 1.7.3 on takes it over). */
    val bbr3: Boolean = false,
    /** The tunnel's DNS servers as typed, comma-separated; blank = the [MqvpnConfig] default. */
    val dnsServers: String = "",
) {
    enum class SchedulerChoice { DEFAULT, MIN_RTT, WLB, FAILOVER }

    fun schedulerChoice(): SchedulerChoice =
        SchedulerChoice.entries.firstOrNull { it.name == scheduler } ?: SchedulerChoice.DEFAULT

    fun reorderProfileEnum(): MqvpnConfig.ReorderProfile =
        MqvpnConfig.ReorderProfile.entries.firstOrNull { it.name == reorderProfile }
            ?: MqvpnConfig.ReorderProfile.CELLULAR_BOND

    fun hybridTcpModeEnum(): MqvpnConfig.HybridTcpMode =
        MqvpnConfig.HybridTcpMode.entries.firstOrNull { it.name == hybridTcpMode }
            ?: MqvpnConfig.HybridTcpMode.AUTO

    fun parsedReorderPorts(): List<Int> =
        reorderPorts.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..65535 }

    private fun redundantTokens(): List<String> = redundantPorts.split(",").map { it.trim() }

    /** Distinct valid ports; call only when [redundantPortsValid]. */
    fun parsedRedundantPorts(): List<Int> =
        if (redundantPorts.isBlank()) emptyList()
        else redundantTokens().mapNotNull { it.toIntOrNull() }.filter { it in 1..65535 }.distinct()

    /** Same rule as the C parser: all-or-nothing, never degrades to "all UDP". */
    fun redundantPortsValid(): Boolean {
        if (redundantPorts.isBlank()) return true
        val t = redundantPorts.trim()
        val tokens = redundantTokens()
        return t.length < 255 && tokens.size <= MAX_REDUNDANT_PORTS &&
            tokens.all { (it.toIntOrNull() ?: -1) in 1..65535 }
    }

    private fun dnsTokens(): List<String> =
        dnsServers.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** The DNS list (upstream's rules, but spaces and semicolons separate too); null when not usable. */
    private fun parsedDnsServers(): List<String>? = DnsServersField.parse(dnsTokens().distinct().joinToString(","))

    private fun excludedTokens(): List<String> =
        excludedRoutes.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    data class WgDevice(val name: String, val priv: String, val pub: String) {
        val empty get() = priv.isBlank()
    }

    /**
     * Devices by slot: slot i has the fixed address .(2+i), which is also in the device's own
     * config. A removed device therefore leaves its slot empty (priv ""), with a key nobody
     * has as a stand-in, instead of moving the ones after it to other addresses.
     */
    fun wgSlots(): List<WgDevice> = wgDevices.split(';').mapNotNull { e ->
        val f = e.split('|')
        if (f.size == 3 && f[2].isNotBlank()) WgDevice(f[0], f[1], f[2]) else null
    }

    /** [d] in the first empty slot, else at the end. */
    fun withWgDevice(d: WgDevice): DemoSettings {
        val slots = wgSlots()
        val free = slots.indexOfFirst { it.empty }
        return withWgDevices(if (free < 0) slots + d else slots.mapIndexed { i, x -> if (i == free) d else x })
    }

    /** [standIn]: public key of a private key that was thrown away. */
    fun withoutWgDevice(slot: Int, standIn: String): DemoSettings =
        withWgDevices(wgSlots().mapIndexed { i, x -> if (i == slot) WgDevice("", "", standIn) else x }.dropLastWhile { it.empty })

    fun wgDeviceList(): List<WgDevice> = wgDevices.split(';').mapNotNull { e ->
        val f = e.split('|')
        if (f.size == 3 && f[1].isNotBlank() && f[2].isNotBlank()) WgDevice(f[0], f[1], f[2]) else null
    }

    fun withWgDevices(list: List<WgDevice>): DemoSettings =
        copy(wgDevices = list.joinToString(";") { "${it.name.replace('|', ' ').replace(';', ' ')}|${it.priv}|${it.pub}" })

    fun wgValid(): Boolean = !wgEnabled || wgPort in 1024..65535

    fun excludedAppSet(): Set<String> =
        excludedApps.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun withExcludedApp(pkg: String, excluded: Boolean): DemoSettings {
        val set = excludedAppSet().toMutableSet()
        if (excluded) set.add(pkg) else set.remove(pkg)
        return copy(excludedApps = set.sorted().joinToString(","))
    }

    /** Every entry is "ip/prefix" (or a bare IP); call only when [excludedRoutesValid]. */
    fun parsedExcludedRoutes(): List<String> = excludedTokens().map { t ->
        if ('/' in t) t else if (':' in t) "$t/128" else "$t/32"
    }.distinct()

    fun excludedRoutesValid(): Boolean = excludedTokens().all { t ->
        val ip = t.substringBefore('/')
        val max = if (':' in ip) 128 else 32
        val p = if ('/' in t) t.substringAfter('/').toIntOrNull() else max
        isIpLiteral(ip) && p != null && p in 1..max
    }

    fun socksValid(): Boolean =
        !socksEnabled || (socksPort in 1024..65535 && socksUser.isNotBlank() && socksPass.length >= 4)

    fun pathMtuValid(): Boolean = pathMtu == 0 || pathMtu in 1280..9000

    fun distinctValidPortCount(): Int = parsedReorderPorts().distinct().size

    /** Tokens that are non-blank after trimming but don't parse as a valid 1..65535 port. */
    fun invalidPortTokens(): List<String> =
        reorderPorts.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() && (it.toIntOrNull() ?: -1) !in 1..65535 }

    /** Fails on an invalid redundant port list instead of widening it to all UDP. */
    fun toMqvpnConfig(): MqvpnConfig {
        require(!redundantEnabled || redundantPortsValid()) {
            "Redundant Ports is not a valid port list"
        }
        require(serverPin.isEmpty() || !insecure) { "A pinned server cannot also trust any certificate" }
        val dns = requireNotNull(parsedDnsServers()) { "DNS servers is not a valid address list" }
        val config = MqvpnConfig(
            serverAddress = serverAddress.trim(),
            serverPort = serverPort,
            tlsServerName = tlsServerName.trim().ifEmpty { null },
            authKey = authKey.trim(),
            insecure = insecure,
            serverPin = serverPin.ifEmpty { null },
            killSwitch = killSwitch,
            reorderEnabled = reorderEnabled,
            reorderProfile = reorderProfileEnum(),
            reorderPorts = parsedReorderPorts(),
            redundantEnabled = redundantEnabled,
            redundantPorts = parsedRedundantPorts(),
            hybridEnabled = hybridEnabled,
            hybridTcpMode = hybridTcpModeEnum(),
            bluetoothPathEnabled = bluetoothPathEnabled,
            pathMtu = pathMtu,
            excludedRoutes = parsedExcludedRoutes(),
            excludedApps = excludedAppSet().sorted(),
            wgPort = if (wgEnabled && wgDeviceList().isNotEmpty() && wgKey.isNotEmpty() && wgValid()) wgPort else 0,
            wgPrivateKey = if (wgEnabled) wgKey else "",
            wgPeers = if (wgEnabled) wgSlots().map { it.pub } else emptyList(),
            socksPort = if (socksEnabled) socksPort else 0,
            socksUser = socksUser.trim(),
            socksPass = socksPass,
            nativeTunPath = nativeTunPath,
            nativeEngineLoop = nativeEngineLoop,
            engineHighPriority = engineHighPriority,
            socksBlockQuic = socksEnabled && socksBlockQuic,
            pathHealth = pathHealth,
            idleSleep = idleSleep,
            smallUdpCopies = smallUdpCopies,
            ipv6Transport = ipv6Transport,
            wifiLoginBypass = wifiLoginBypass,
            pmtud = pmtud,
            wifiPathEnabled = pathWifi,
            cellularPathEnabled = pathCellular,
            ethernetPathEnabled = pathEthernet,
            wifiPathBackup = PathType.WIFI.name in backupPaths,
            cellularPathBackup = PathType.CELLULAR.name in backupPaths,
            ethernetPathBackup = PathType.ETHERNET.name in backupPaths,
            bluetoothPathBackup = PathType.BLUETOOTH.name in backupPaths,
            reconnect = autoReconnect,
            scheduler = when (schedulerChoice()) {
                SchedulerChoice.WLB -> MqvpnConfig.Scheduler.WLB
                SchedulerChoice.FAILOVER -> MqvpnConfig.Scheduler.FAILOVER
                else -> MqvpnConfig.Scheduler.MIN_RTT
            },
            requestServerScheduler = schedulerChoice() != SchedulerChoice.DEFAULT,
            // bbr2 slows a path down after random losses, which can leave it too slow for its full copy.
            cc = when {
                redundantEnabled -> MqvpnConfig.CongestionControl.BBR
                bbr3 -> MqvpnConfig.CongestionControl.BBR3
                lossTolerant -> MqvpnConfig.CongestionControl.BBR2
                else -> MqvpnConfig.CongestionControl.BBR2_STRICT
            },
        )
        return if (dns.isEmpty()) config else config.copy(dnsServers = dns)
    }

    fun hostValid(): Boolean = serverAddress.trim().isNotBlank()

    fun portValid(): Boolean = serverPort in 1..65535

    fun reorderPortsValid(): Boolean = !reorderEnabled || parsedReorderPorts().isNotEmpty()

    fun dnsServersValid(): Boolean = parsedDnsServers() != null

    /** With every transport off no path is admitted and the tunnel never connects. */
    fun pathPolicyValid(): Boolean = pathWifi || pathCellular || pathEthernet || bluetoothPathEnabled

    fun isValid(): Boolean = hostValid() && portValid() && reorderPortsValid() &&
        (!redundantEnabled || redundantPortsValid()) && pathPolicyValid() && dnsServersValid() && pathMtuValid() && excludedRoutesValid() && socksValid() && wgValid()

    companion object {
        /** Typical hotspot/tethering ranges (Android picks a random /24 in them); 192.168/16 stays in the VPN for home LANs. */
        const val HOTSPOT_PRESET = "10.0.0.0/8, 172.16.0.0/12"

        /** Distinct reorder ports the SDK honors; mirrors `MQVPN_REORDER_MAX_RULES` (sdk-core ReorderPlan.kt, src/reorder.h). */
        const val MAX_REORDER_PORTS = 16

        /** Mirrors `MQVPN_REDUNDANT_MAX_PORTS` in libmqvpn. */
        const val MAX_REDUNDANT_PORTS = 16
    }
}

/** IPv4 dotted quad or IPv6 (with at most one "::", optional trailing IPv4), no zone id. */
fun isIpLiteral(s: String): Boolean {
    val v4 = Regex("^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$")
    if (v4.matches(s)) return true
    if (':' !in s || s.length > 45) return false
    var t = s
    val lastColon = t.lastIndexOf(':')
    if ('.' in t.substring(lastColon + 1)) {
        if (!v4.matches(t.substring(lastColon + 1))) return false
        t = t.substring(0, lastColon + 1) + "0:0"
    }
    val halves = t.split("::")
    if (halves.size > 2) return false
    fun groups(h: String): List<String>? =
        if (h.isEmpty()) emptyList() else h.split(':').takeIf { g -> g.all { Regex("^[0-9a-fA-F]{1,4}$").matches(it) } }
    val a = groups(halves[0]) ?: return false
    val b = if (halves.size == 2) groups(halves[1]) ?: return false else emptyList()
    val n = a.size + b.size
    return if (halves.size == 2) n <= 7 else n == 8
}

/** The desktop-style "how to split traffic" choices, plus BACKUP (failover). */
enum class SplitChoice { THROUGHPUT, LOW_LATENCY, REDUNDANT, BACKUP }

/** DEFAULT is shown as LOW_LATENCY (its real conversion is MIN_RTT without a server request). */
fun DemoSettings.splitChoice(): SplitChoice = when {
    redundantEnabled -> SplitChoice.REDUNDANT
    schedulerChoice() == DemoSettings.SchedulerChoice.WLB -> SplitChoice.THROUGHPUT
    schedulerChoice() == DemoSettings.SchedulerChoice.FAILOVER -> SplitChoice.BACKUP
    else -> SplitChoice.LOW_LATENCY
}

fun DemoSettings.applySplitChoice(c: SplitChoice): DemoSettings = when (c) {
    SplitChoice.THROUGHPUT -> copy(scheduler = DemoSettings.SchedulerChoice.WLB.name, redundantEnabled = false)
    SplitChoice.LOW_LATENCY -> copy(scheduler = DemoSettings.SchedulerChoice.MIN_RTT.name, redundantEnabled = false)
    SplitChoice.REDUNDANT -> copy(scheduler = DemoSettings.SchedulerChoice.MIN_RTT.name, redundantEnabled = true)
    SplitChoice.BACKUP -> copy(scheduler = DemoSettings.SchedulerChoice.FAILOVER.name, redundantEnabled = false)
}

/** What a Paths card shows for a connection type while the split is Backup. */
enum class PathRole { USE, BACKUP, OFF }

fun DemoSettings.roleOf(type: PathType, on: Boolean): PathRole = when {
    !on -> PathRole.OFF
    type.name in backupPaths -> PathRole.BACKUP
    else -> PathRole.USE
}

/** [setOn] switches [type] on or off. Off leaves it among the backups, so switching it back on keeps the role. */
fun DemoSettings.withRole(type: PathType, role: PathRole, setOn: (DemoSettings, Boolean) -> DemoSettings): DemoSettings {
    val s = setOn(this, role != PathRole.OFF)
    return when (role) {
        PathRole.OFF -> s
        PathRole.BACKUP -> s.copy(backupPaths = s.backupPaths + type.name)
        PathRole.USE -> s.copy(backupPaths = s.backupPaths - type.name)
    }
}

/** The server part of [link] replaces this one's; everything else is kept. */
fun DemoSettings.withLink(link: MqvpnLink): DemoSettings =
    copy(
        serverAddress = link.host, serverPort = link.port, authKey = link.authKey,
        serverPin = link.pin, insecure = false, tlsServerName = "",
    )

/**
 * "Recommended" (lab-measured, see lab/README: callsim + flaky_test):
 * Low latency split with the server asked to do the same (calls: ~10 ms
 * instead of 15-20 ms and a sixth of the jitter of Throughput, same bulk
 * rate, better on flaky Wi-Fi), TCP boost, reorder, native packet path,
 * path health, idle sleep of mobile data, copies of small call/DNS packets;
 * the unproven experiments off. Server, keys, kill switch,
 * DNS, routes, proxy credentials and the chosen connections stay as they are.
 */
fun DemoSettings.recommended(): DemoSettings = applySplitChoice(SplitChoice.LOW_LATENCY).copy(
    hybridEnabled = true,
    hybridTcpMode = MqvpnConfig.HybridTcpMode.AUTO.name,
    reorderEnabled = true,
    nativeTunPath = true,
    nativeEngineLoop = false,
    engineHighPriority = false,
    ackOnFastestPath = false,
    pathHealth = true,
    idleSleep = true,
    smallUdpCopies = true,
    lossTolerant = true,
    bbr3 = false,
    pathMtu = 0,
    socksBlockQuic = if (socksEnabled) true else socksBlockQuic,
)

fun DemoSettings.isRecommended(): Boolean = recommended() == this
