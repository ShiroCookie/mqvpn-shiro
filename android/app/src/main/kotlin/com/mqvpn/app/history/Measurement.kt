// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.history

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.SettingsRepository
import com.mqvpn.app.ui.fmtMbps
import com.mqvpn.app.ui.ifaceType
import com.mqvpn.app.ui.pathStatusName
import com.mqvpn.sdk.core.MqvpnManager
import com.mqvpn.sdk.core.model.MqvpnConfig.Scheduler
import com.mqvpn.sdk.core.model.MqvpnState
import com.mqvpn.sdk.core.model.Negotiation
import com.mqvpn.sdk.core.model.PathDetail
import com.mqvpn.sdk.core.model.PathInfo
import com.mqvpn.sdk.core.model.ServerStats
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** [cpuMs]: CPU time so far; [waitMs]: time it was ready to run and got no core; [core]: where it ran last. */
data class ThreadSample(val name: String, val cpuMs: Long, val waitMs: Long? = null, val core: Int? = null)

/**
 * [cpuMs]: CPU time of the app so far; [threads]: by id; [clocks]: core to (now, highest) in MHz;
 * [heat]: what the phone says about its temperature. What it does not tell is left out.
 */
data class CpuSample(
    val cpuMs: Long,
    val threads: Map<Int, ThreadSample>,
    val clocks: Map<Int, Pair<Long, Long>> = emptyMap(),
    val heat: String? = null,
)

/**
 * One line of text per second and connection, made from the counters. The text is meant to be
 * passed on: no server, no addresses, no network names, no keys (an interface of an unknown
 * kind is "Other").
 */
class MeasurementLog {
    private class Seen(val path: PathInfo, val detail: PathDetail?)
    private class Sum(var rx: Long = 0, var tx: Long = 0, var peakRx: Long = 0)

    private var last = emptyMap<Long, Seen>()
    private var lastCpu: CpuSample? = null
    private var lastMs = 0L
    private var firstMs = 0L
    private val rows = StringBuilder()
    private val sums = linkedMapOf<String, Sum>()
    private var peakAll = 0L

    private class ServerSum(var bits: Long = 0, var ms: Long = 0, var sent: Long = 0, var lost: Long = 0, var resent: Long = 0)

    private var server: ServerStats? = null
    private val serverSums = linkedMapOf<String, ServerSum>()
    private var serverCpuPeak = 0L

    /** [nowMs]: a monotonic clock. The first call only sets the starting point. */
    fun add(
        nowMs: Long, state: MqvpnState, paths: List<PathInfo>, details: List<PathDetail>, cpu: CpuSample,
        fromServer: ServerStats? = null,
    ) {
        val now = paths.associate { p -> p.handle to Seen(p, details.firstOrNull { it.handle == p.handle }) }
        val prevCpu = lastCpu
        val dt = nowMs - lastMs
        if (prevCpu == null) {
            firstMs = nowMs
        } else if (dt > 0) {
            val t = String.format(Locale.US, "%.1f", (nowMs - firstMs) / 1000.0)
            var all = 0L
            for ((handle, s) in now) {
                val p = s.path
                val before = last[handle]
                // counters start again after a reconnect
                val rx = before?.let { p.bytesRx - it.path.bytesRx }?.takeIf { it >= 0 } ?: 0
                val tx = before?.let { p.bytesTx - it.path.bytesTx }?.takeIf { it >= 0 } ?: 0
                val name = lineName(p.iface)
                val sum = sums.getOrPut(name) { Sum() }
                sum.rx += rx
                sum.tx += tx
                sum.peakRx = maxOf(sum.peakRx, rx * 8000 / dt)
                all += rx * 8000 / dt
                val d = s.detail
                val b = before?.detail
                val sent = if (d != null && b != null) d.pktSent - b.pktSent else 0
                val lost = if (d != null && b != null) d.pktLost - b.pktLost else 0
                val got = if (d != null && b != null) d.pktRecv - b.pktRecv else 0
                row(
                    t, name, pathStatusName(p.status), fmtMbps(rx * 8000 / dt), fmtMbps(tx * 8000 / dt),
                    d?.let { it.srttUs / 1000 } ?: p.srttMs, d?.let { it.minRttUs / 1000 } ?: "",
                    d?.let { it.cwnd / 1024 } ?: "", d?.let { it.inFlight / 1024 } ?: "",
                    maxOf(sent, 0), maxOf(lost, 0), maxOf(got, 0),
                )
            }
            peakAll = maxOf(peakAll, all)
            val busiest = cpu.threads
                .map { (id, v) -> Triple(v, prevCpu.threads[id], v.cpuMs - (prevCpu.threads[id]?.cpuMs ?: v.cpuMs)) }
                .maxByOrNull { it.third }
            rows.append(t).append(",phone,").append(state::class.simpleName ?: "?").append(",cpu ")
                .append((cpu.cpuMs - prevCpu.cpuMs) * 100 / dt).append("%")
            busiest?.let { (thread, before, ms) ->
                rows.append(",busiest thread ").append(thread.name.replace(',', ' ')).append(' ').append(ms * 100 / dt).append('%')
                val waited = before?.waitMs?.let { w -> thread.waitMs?.minus(w) }
                waited?.let { rows.append(",waiting for a core ").append(it * 100 / dt).append('%') }
                thread.core?.let { core ->
                    rows.append(",on core ").append(core)
                    cpu.clocks[core]?.let { (mhz, max) -> rows.append(" at ").append(mhz).append(" of ").append(max).append(" MHz") }
                }
            }
            cpu.heat?.let { rows.append(',').append(it) }
            rows.append('\n')
            ServerRates.between(server, fromServer)?.let { addServer(t, it, paths) }
        }
        if (fromServer != null) server = fromServer
        last = now
        lastCpu = cpu
        lastMs = nowMs
    }

    private fun addServer(t: String, r: ServerRates, paths: List<PathInfo>) {
        for (l in r.lines) {
            val name = paths.firstOrNull { it.handle == l.line.handle }?.let { lineName(it.iface) } ?: "Other"
            val sum = serverSums.getOrPut(name) { ServerSum() }
            sum.bits += l.bps * r.ms / 1000
            sum.ms += r.ms
            sum.sent += l.sent
            sum.lost += l.lost
            sum.resent += l.resentBytes
            row(
                t, "server to $name", "", fmtMbps(l.bps), "", l.line.srttUs / 1000, l.line.minRttUs / 1000,
                l.line.cwnd / 1024, l.line.inFlight / 1024, l.sent, l.lost, "", l.resentBytes / 1024,
            )
        }
        serverCpuPeak = maxOf(serverCpuPeak, r.cpuPercent)
        rows.append(t).append(",server,cpu ").append(r.cpuPercent).append("% of one core\n")
    }

    private fun row(vararg v: Any) {
        v.joinTo(rows, ",")
        rows.append('\n')
    }

    /** [head]: lines about the phone, the app and its settings. */
    fun report(head: List<String>): String = buildString {
        val ms = (lastMs - firstMs).coerceAtLeast(1)
        appendLine("mqvpn measurement, ${(ms + 500) / 1000} s")
        head.forEach(::appendLine)
        appendLine()
        for ((name, s) in sums) {
            appendLine("$name: down ${fmtMbps(s.rx * 8000 / ms)} average, ${fmtMbps(s.peakRx)} peak; up ${fmtMbps(s.tx * 8000 / ms)} average (Mbps)")
        }
        appendLine("Together: down ${fmtMbps(sums.values.sumOf { it.rx } * 8000 / ms)} average, ${fmtMbps(peakAll)} peak (Mbps)")
        appendLine()
        val s = server
        if (s == null) {
            appendLine("Server: gave no figures (it needs version 1.7.4 or later)")
        } else {
            appendLine("Server: ${s.version}, speed control ${s.ccName}, scheduler ${s.scheduler ?: "?"}, cpu up to $serverCpuPeak% of one core")
            for ((name, x) in serverSums) {
                val loss = if (x.sent > 0) String.format(Locale.US, "%.2f", x.lost * 100.0 / x.sent) else "0"
                appendLine(
                    "Server to $name: ${fmtMbps(x.bits * 1000 / x.ms.coerceAtLeast(1))} average (Mbps), $loss% lost, ${x.resent / 1024} KiB sent again on another line",
                )
            }
        }
        appendLine()
        appendLine("The server's rows are up to a second older than the phone's.")
        appendLine("second,line,status,down_mbps,up_mbps,rtt_ms,lowest_rtt_ms,send_window_kib,on_the_way_kib,packets_sent,packets_lost,packets_received,sent_again_kib")
        append(rows)
    }

    companion object {
        internal fun lineName(iface: String) = when (ifaceType(iface).name) {
            "WIFI" -> "Wi-Fi"
            "CELLULAR" -> "Cellular"
            "ETHERNET" -> "Ethernet"
            "BLUETOOTH" -> "Bluetooth"
            else -> "Other"
        }

        /** The settings that matter for speed, nothing that identifies the server or the user. */
        fun settingsLines(s: DemoSettings): List<String> = listOf(
            "Settings: ${SessionRecorder.modeLabel(s)}",
            "Packet size: ${if (s.pathMtu == 0) "automatic" else s.pathMtu.toString()}, adjusts itself: ${yes(s.pmtud)}",
            "IPv6 to the server: ${yes(s.ipv6Transport)}, hotspot proxy: ${yes(s.socksEnabled)}, WireGuard gateway: ${yes(s.wgEnabled)}",
            "Keeps speed despite packet loss: ${yes(s.lossTolerant || s.bbr3)}, BBR3: ${yes(s.bbr3 && !s.redundantEnabled)}",
        )

        fun yes(b: Boolean) = if (b) "yes" else "no"
    }
}

/**
 * Writes down one minute of the running tunnel for whoever looks into its speed. Lives in the
 * application, so the user can leave for a speed test app meanwhile. Kept in memory only.
 */
@Singleton
class MeasurementRecorder @Inject constructor(
    private val manager: MqvpnManager,
    private val settings: SettingsRepository,
    @ApplicationContext private val context: Context,
) {
    sealed interface Ui {
        data object Idle : Ui
        /** [doing]: what the speed test measures right now, null while only recording. */
        data class Running(val secondsLeft: Int, val doing: String? = null) : Ui
        /** [speed]: a line per round of the speed test, or why there is none. */
        data class Done(val text: String, val speed: List<String> = emptyList()) : Ui
    }

    /** [secs] per direction, the first two not counted; [eachLine]: also every line alone. */
    enum class Test(val secs: Int, val eachLine: Boolean) { SHORT(5, false), FULL(10, true) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ui = MutableStateFlow<Ui>(Ui.Idle)
    val ui: StateFlow<Ui> = _ui.asStateFlow()
    private var job: Job? = null

    @Volatile private var stop = false

    /**
     * Main thread. Every speed test is recorded: with [test] the recording lasts as long as the
     * test, else a minute. A test started while one runs joins it and ends it.
     */
    fun start(test: Test? = null) {
        if (job?.isActive == true) {
            if (test == null || doing != null) return
            doing = "Speed test"
            _ui.value = Ui.Running(seconds(test), doing)
            joining = test
            return
        }
        stop = false
        doing = test?.let { "Speed test" }
        joining = test
        _ui.value = Ui.Running(seconds(test), doing)
        job = scope.launch {
            val log = MeasurementLog()
            // at the start: they can be changed while this runs
            val head = head()
            // the server is asked only while someone listens
            val listener = launch { manager.serverStats.collect {} }
            var speed: Deferred<List<String>>? = null
            var left = seconds(null)
            while (true) {
                joining?.let {
                    joining = null
                    left = seconds(it)
                    speed = async { runCatching { speedTest(it) }.getOrElse { listOf("The speed test failed.") } }
                }
                log.add(SystemClock.elapsedRealtime(), manager.vpnState.value, manager.paths.value, manager.pathDetails.value, cpu(), manager.serverStats.value)
                if (speed?.isCompleted ?: (left == 0 || stop)) break
                _ui.value = Ui.Running(left, doing)
                delay(1_000)
                if (left > 0) left--
            }
            listener.cancel()
            val results = speed?.await().orEmpty()
            _ui.value = Ui.Done(log.report(head + results.map { "Speed test: $it" }), results)
        }
    }

    private fun seconds(test: Test?): Int {
        if (test == null) return SECONDS
        val lines = if (test.eachLine) working().size else 1
        val rounds = if (lines > 1) lines + 1 else 1
        // changing the lines takes a few seconds more
        return rounds * test.secs * 2 + (rounds - 1) * 3
    }

    /** A test the running recording is to start. */
    @Volatile private var joining: Test? = null

    @Volatile private var doing: String? = null

    private fun working() = manager.paths.value.filter { it.status == PATH_ACTIVE }

    private suspend fun speedTest(test: Test): List<String> {
        if (manager.negotiated.value.hybrid != Negotiation.ON) return listOf("It needs TCP boost, which is off.")
        // mobile data may be at rest; under Backup Standby is its place
        val info = (manager.vpnState.value as? MqvpnState.Connected)?.tunnelInfo
        if (info?.requestedScheduler != Scheduler.FAILOVER && info?.requestedScheduler != Scheduler.BACKUP_FEC) {
            val resting = manager.paths.value.filter { it.status == PATH_STANDBY }
            if (resting.isNotEmpty()) {
                hold(resting, 0)
                waitFor { p -> resting.none { r -> p.any { it.handle == r.handle && it.status == PATH_STANDBY } } }
            }
        }
        val all = working()
        val names = all.map { MeasurementLog.lineName(it.iface) }
        val out = mutableListOf<String>()
        val together = round(names.joinToString(" + ").ifEmpty { "Tunnel" }, test)
        if (stop) return listOf("Stopped.")
        if (together.downBps == null) return listOf("The server gave no answer. It needs version 1.7.9 or later.")
        out += together.text()
        if (test.eachLine && all.size > 1) for ((line, name) in all.zip(names)) {
            if (stop) break
            val others = all.filter { it.handle != line.handle }
            doing = "$name alone"
            try {
                // they come back by themselves should this app die in between
                hold(others, test.secs * 2_000 + 10_000)
                val alone = waitFor { p -> others.none { o -> p.any { it.handle == o.handle && it.status == PATH_ACTIVE } } }
                out += if (alone) round("$name alone", test).text() else "$name alone: not possible right now"
            } finally {
                withContext(NonCancellable) {
                    hold(others, 0)
                    waitFor { p -> others.all { o -> p.any { it.handle == o.handle && it.status == PATH_ACTIVE } } }
                }
            }
        }
        return out
    }

    private suspend fun hold(lines: List<PathInfo>, ms: Int) =
        withContext(Dispatchers.Main) { lines.forEach { manager.holdPath(it.handle, ms) } }

    private suspend fun waitFor(ready: (List<PathInfo>) -> Boolean): Boolean =
        withTimeoutOrNull(5_000) { manager.paths.first(ready) } != null

    private fun round(name: String, test: Test): SpeedResult {
        fun one(up: Boolean): Long? {
            if (stop) return null
            doing = name + if (up) ", upload" else ", download"
            return SpeedTest().measure(up, WARMUP_MS, test.secs * 1_000 - WARMUP_MS) { stop }
        }
        return SpeedResult(name, one(false), one(true))
    }

    /** Ends early; what was written down so far stays. */
    fun stop() {
        stop = true
    }

    private suspend fun head(): List<String> {
        val info = (manager.vpnState.value as? MqvpnState.Connected)?.tunnelInfo
        val n = manager.negotiated.value
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        return listOf(
            "App $version, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}",
        ) + MeasurementLog.settingsLines(settings.settings.first()) + listOf(
            "In the tunnel: MTU ${info?.mtu ?: "?"}, IPv6: ${info?.let { MeasurementLog.yes(it.hasV6) } ?: "?"}, " +
                "scheduler of the server: ${info?.serverScheduler ?: "?"}, TCP boost: ${n.hybrid ?: "?"}, Reorder: ${n.reorder ?: "?"}",
        )
    }

    private fun cpu() = CpuSample(
        Process.getElapsedCpuTime(),
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { t ->
            // "id (name) state …": utime and stime are the 12th and 13th field after the name
            val s = runCatching { File(t, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val f = s.substringAfterLast(") ").split(' ')
            val ticks = (f.getOrNull(11)?.toLongOrNull() ?: 0) + (f.getOrNull(12)?.toLongOrNull() ?: 0)
            // "ns on a core, ns waiting for one, times it ran"
            val wait = runCatching { File(t, "schedstat").readText().split(' ')[1].toLong() / 1_000_000 }.getOrNull()
            t.name.toInt() to ThreadSample(
                s.substringAfter('(').substringBeforeLast(')'), ticks * 1000 / TICKS_PER_S, wait, f.getOrNull(36)?.toIntOrNull(),
            )
        }.toMap(),
        (0 until Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt()).mapNotNull { core ->
            val now = mhz(core, "scaling_cur_freq") ?: return@mapNotNull null
            core to (now to (mhz(core, "cpuinfo_max_freq") ?: return@mapNotNull null))
        }.toMap(),
        heat(),
    )

    private fun mhz(core: Int, name: String): Long? =
        runCatching { File("/sys/devices/system/cpu/cpu$core/cpufreq/$name").readText().trim().toLong() / 1000 }.getOrNull()

    /** Status 0: no throttling, 6: about to switch off. Headroom 1.0: heavy throttling starts. */
    private fun heat(): String? = runCatching {
        val power = context.getSystemService(PowerManager::class.java)
        listOfNotNull(
            if (Build.VERSION.SDK_INT >= 29) "heat status ${power.currentThermalStatus}" else null,
            if (Build.VERSION.SDK_INT >= 30) {
                power.getThermalHeadroom(0).takeUnless { it.isNaN() }?.let { String.format(Locale.US, "of the heat limit %.2f", it) }
            } else {
                null
            },
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.takeIf { it > 0 }
                ?.let { String.format(Locale.US, "battery %.1f C", it / 10.0) },
        ).joinToString(",").ifEmpty { null }
    }.getOrNull()

    private companion object {
        const val SECONDS = 60
        const val WARMUP_MS = 2_000L
        const val PATH_ACTIVE = 1 // MQVPN_PATH_ACTIVE
        const val PATH_STANDBY = 3 // MQVPN_PATH_STANDBY
        val TICKS_PER_S = Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1)
    }
}
