package com.mqvpn.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import com.mqvpn.app.R
import com.mqvpn.sdk.network.NetworkMonitor
import com.mqvpn.sdk.network.PathType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Wi-Fi login pages (captive portals) while the VPN runs (MqvpnConfig.wifiLoginBypass).
 *
 * The tunnel only uses validated networks, so a hotel Wi-Fi before its login is not a
 * path yet and mqvpn keeps running over mobile data. The login page itself is opened
 * by Android's sign-in app, which binds to the Wi-Fi network; that only works when the
 * app is outside the VPN, so [signInPackages] are excluded from the tunnel. After the
 * login the Wi-Fi becomes validated and the tunnel picks it up as a new path.
 */
internal object WifiLogin {
    internal fun isSystem(flags: Int) =
        flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

    private const val TAG = "WifiLogin"

    /** Known sign-in apps (AOSP, Google mainline); others are found via the intent below. */
    private val KNOWN = listOf("com.android.captiveportallogin", "com.google.android.captiveportallogin")

    /**
     * System packages that handle android.net.conn.CAPTIVE_PORTAL, i.e. the sign-in app.
     * Only those: any other app could declare the same intent and so slip past the VPN.
     */
    fun signInPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val found = mutableSetOf<String>()
        try {
            val i = Intent(ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN)
            val list = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(i, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(i, PackageManager.MATCH_ALL)
            }
            list.mapNotNullTo(found) { it.activityInfo?.packageName }
        } catch (e: Exception) {
            Log.w(TAG, "sign-in app lookup failed: $e")
        }
        for (p in KNOWN) {
            try {
                pm.getPackageInfo(p, 0)
                found += p
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        return found.filterTo(mutableSetOf()) { p ->
            try {
                isSystem(pm.getApplicationInfo(p, 0).flags)
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }
}

/**
 * Auto-accept settings (main process, SharedPreferences "wifi_login"): on/off and the
 * portal hosts the user approved. WIFIonICE and REWE are approved from the start.
 */
object WifiLoginPrefs {
    private const val FILE = "wifi_login"
    private const val AUTO = "auto_accept"
    private const val HOSTS = "hosts"
    val DEFAULT_HOSTS = setOf("wifionice.de", "iceportal.de", "rewe-wlan.conn4.com")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun autoAccept(ctx: Context): Boolean = prefs(ctx).getBoolean(AUTO, true)
    fun setAutoAccept(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(AUTO, on).apply()

    fun hosts(ctx: Context): Set<String> = prefs(ctx).getStringSet(HOSTS, null)?.toSet() ?: DEFAULT_HOSTS

    fun setHosts(ctx: Context, hosts: Set<String>) = prefs(ctx).edit().putStringSet(HOSTS, hosts.toSet()).apply()

    fun addHost(ctx: Context, host: String) = setHosts(ctx, hosts(ctx) + approvable(host))

    /** login.hotel-wifi.example → hotel-wifi.example, so the whole portal counts. */
    fun approvable(host: String): String {
        val parts = host.lowercase().trimEnd('.').split('.')
        // portal.co.uk is a site of its own: approving "co.uk" would approve a whole country
        val registry = parts.size == 3 && parts[1].length <= 3 && parts[2].length == 2
        return if (parts.size > 2 && !registry && parts.first() in setOf("www", "login", "portal", "hotspot", "wifi", "auth", "captive")) {
            parts.drop(1).joinToString(".")
        } else {
            parts.joinToString(".")
        }
    }

    fun matches(hosts: Collection<String>, host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return hosts.any { a -> h == a || h.endsWith(".$a") }
    }
}

/** The Wi-Fi login notifications; usable from the main and the :portal process. */
internal object WifiLoginNotice {
    const val CHANNEL_ID = "mqvpn_wifi_login"
    private const val ID = 4711
    const val ACTION_APPROVE = "com.mqvpn.app.action.WIFI_LOGIN_APPROVE"
    const val ACTION_LOGGED_IN = "com.mqvpn.app.action.WIFI_LOGGED_IN"
    const val ACTION_GAVE_UP = "com.mqvpn.app.action.WIFI_LOGIN_GAVE_UP"
    const val EXTRA_HOST = "host"

    private fun nm(ctx: Context) = ctx.getSystemService<NotificationManager>()

    fun createChannel(ctx: Context) {
        nm(ctx)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Wi-Fi login", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Hotel or train Wi-Fi that needs a login while mqvpn is running"
            },
        )
    }

    private fun wifiSettings(ctx: Context) = PendingIntent.getActivity(
        ctx, 0,
        Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Our own login page window, bound to the Wi-Fi – works even when Android saw no portal. */
    private fun loginPage(ctx: Context, network: Network, url: String?) = PendingIntent.getActivity(
        ctx, 1,
        Intent(ctx, PortalActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(PortalService.EXTRA_NETWORK, network)
            .putExtra(PortalService.EXTRA_URL, url),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun base(ctx: Context, network: Network? = null, url: String? = null) =
        NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(network?.let { loginPage(ctx, it, url) } ?: wifiSettings(ctx))

    private fun post(ctx: Context, b: NotificationCompat.Builder) {
        createChannel(ctx)
        try {
            nm(ctx)?.notify(ID, b.build())
        } catch (e: SecurityException) {
            Log.w("WifiLogin", "no notification permission: $e")
        }
    }

    fun cancel(ctx: Context) = nm(ctx)?.cancel(ID)

    private const val MANUAL_HOW =
        "mqvpn stays connected over your other networks. Tap here to open the login page – it goes " +
            "over the Wi-Fi, around the VPN. After the login the Wi-Fi joins the tunnel by itself."

    /** A Wi-Fi wants a login and nothing is done automatically. */
    fun needed(ctx: Context, network: Network?, url: String?) = post(
        ctx,
        base(ctx, network, url).setContentTitle("Wi-Fi needs a login")
            .setContentText("mqvpn stays connected. Tap to open the login page.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(MANUAL_HOW)),
    )

    /** Portal not approved yet: offer "always accept on <host>". */
    fun askConsent(ctx: Context, network: Network, host: String, url: String?) {
        val approve = PendingIntent.getBroadcast(
            ctx, host.hashCode(),
            Intent(ACTION_APPROVE).setClass(ctx, WifiLoginReceiver::class.java)
                .putExtra(PortalService.EXTRA_NETWORK, network)
                .putExtra(PortalService.EXTRA_URL, url)
                .putExtra(EXTRA_HOST, host),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val site = WifiLoginPrefs.approvable(host)
        post(
            ctx,
            base(ctx, network, url).setContentTitle("Wi-Fi needs a login ($site)")
                .setContentText("Accept the terms automatically here – now and next time?")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "mqvpn can accept the terms on $site for you, now and whenever you are back. " +
                            "It only ticks terms boxes and presses the accept button – it never types anything. " +
                            "Or tap here to log in by hand.",
                    ),
                )
                .addAction(0, "Always accept here", approve),
        )
    }

    fun working(ctx: Context, host: String) = post(
        ctx,
        base(ctx).setContentTitle("Logging in to Wi-Fi …")
            .setContentText("Accepting the terms on ${WifiLoginPrefs.approvable(host)}")
            .setProgress(0, 0, true),
    )

    fun manual(ctx: Context, network: Network?, url: String?, host: String, why: String) = post(
        ctx,
        base(ctx, network, url).setContentTitle("Wi-Fi login needs you")
            .setContentText("${WifiLoginPrefs.approvable(host)}: $why. Tap to log in by hand.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${WifiLoginPrefs.approvable(host)}: $why.\n\n$MANUAL_HOW")),
    )

    fun done(ctx: Context, auto: Boolean, host: String? = null) = post(
        ctx,
        base(ctx).setContentTitle(if (auto) "Logged in to Wi-Fi automatically" else "Wi-Fi login done")
            .setContentText(
                (host?.let { "${WifiLoginPrefs.approvable(it)}: " } ?: "") + "the Wi-Fi joins the tunnel now.",
            )
            .setTimeoutAfter(15_000),
    )
}

/**
 * "Always accept here" from the notification: remember the portal and log in now.
 * Also the ":portal" process telling this one that a login worked.
 */
class WifiLoginReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val net = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK, Network::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK)
        } ?: return
        if (intent.action == WifiLoginNotice.ACTION_LOGGED_IN) {
            WifiLoginWatcher.running?.loggedIn(net)
            return
        }
        if (intent.action == WifiLoginNotice.ACTION_GAVE_UP) {
            WifiLoginWatcher.running?.gaveUp(net)
            return
        }
        if (intent.action != WifiLoginNotice.ACTION_APPROVE) return
        val host = intent.getStringExtra(WifiLoginNotice.EXTRA_HOST) ?: return
        WifiLoginPrefs.addHost(ctx, host)
        WifiLoginPrefs.setAutoAccept(ctx, true)
        WifiLoginWatcher.startPortal(ctx, net, intent.getStringExtra(PortalService.EXTRA_URL))
    }
}

/**
 * Watches Wi-Fi networks: login needed → auto-accept (approved portals) or a notice.
 * Android flags a portal only when Google's check page is caught; some hotspots let
 * that one through, so validated Wi-Fi is checked once more by [CaptiveProbe].
 */
internal class WifiLoginWatcher(
    private val ctx: Context,
    /** A login through mqvpn worked on this Wi-Fi. */
    private val onLoggedIn: (Network) -> Unit = {},
    /** The Wi-Fi is open, but Android has not validated it (yet): use it anyway. */
    private val onAdmit: (Network) -> Unit = {},
    /** The Wi-Fi is open, but its path was given up: start it again. */
    private val onRenew: (Network) -> Unit = {},
) {
    private val cm = ctx.getSystemService<ConnectivityManager>()
    private val waiting = mutableSetOf<Network>()
    private val auto = mutableSetOf<Network>()
    private val probed = mutableSetOf<Network>()
    /** Portals found by our own check: Android already calls them validated. */
    private val own = mutableSetOf<Network>()
    /** Logged in as far as we can tell, while Android still says portal / not validated. */
    private val open = mutableSetOf<Network>()
    /** Used in the tunnel on our own check, Android has not validated them (yet). */
    private val used = mutableSetOf<Network>()
    private val seen = mutableMapOf<Network, String>()
    /** What the last check of a stalled Wi-Fi found ([stalled]). */
    private val verdict = mutableMapOf<Network, WifiReason>()
    private val checkedAt = mutableMapOf<Network, Long>()
    private val renewedAt = mutableMapOf<Network, Long>()
    /** Names of the Wi-Fi paths that work, validated or not. */
    private var carrying: Set<String> = emptySet()
    private var probes: ScheduledExecutorService? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val portal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            synchronized(waiting) {
                val state = (if (portal) "portal" else if (validated) "validated" else "not validated")
                if (seen[network] != state) {
                    // Android took its approval back, the tunnel drops the Wi-Fi: check anew
                    if (seen[network] == "validated") probed.remove(network)
                    seen[network] = state
                    PortalLog.add(ctx, "Wi-Fi $network: Android says $state")
                }
                if (validated) {
                    open.remove(network)
                    used.remove(network)
                }
                if (portal) {
                    if (network !in open) loginNeeded(network, null)
                } else if (validated && network !in own && waiting.remove(network)) {
                    // with auto-accept the :portal process reports itself
                    if (!auto.remove(network)) WifiLoginNotice.done(ctx, auto = false)
                } else if (probed.add(network)) {
                    // Android says fine, or has not decided: check with other pages, soon and later
                    scheduleProbe(network, 0, validated)
                }
                publish()
            }
        }

        override fun onLost(network: Network) {
            synchronized(waiting) {
                auto.remove(network)
                probed.remove(network)
                own.remove(network)
                open.remove(network)
                used.remove(network)
                seen.remove(network)
                verdict.remove(network)
                checkedAt.remove(network)
                renewedAt.remove(network)
                PortalLog.add(ctx, "Wi-Fi $network gone")
                if (waiting.remove(network) && waiting.isEmpty()) WifiLoginNotice.cancel(ctx)
                publish()
            }
        }
    }

    /**
     * A login worked: from the ":portal" process or [watchLogin] ([sure]: just checked). No
     * news for a Wi-Fi that waited for none. Forgets its state, so a later expiry is noticed
     * again, and gets the Wi-Fi into the tunnel at once, without waiting for Android.
     */
    fun loggedIn(network: Network, sure: Boolean = false) {
        synchronized(waiting) {
            if (!waiting.remove(network)) return
            auto.remove(network)
            own.remove(network)
            used.remove(network)
            probed.remove(network)
            verdict.remove(network)
            checkedAt[network] = SystemClock.elapsedRealtime() // give the path a moment
            if (!isValidated(network)) open += network
            publish()
        }
        PortalLog.add(ctx, "Wi-Fi $network: logged in")
        onLoggedIn(network)
        if (isValidated(network)) return
        if (sure) use(network) else probes?.execute { settle(network, 0) }
    }

    /**
     * The ":portal" process left the login to the user (a notice asks for it): when it
     * works, however it was done, the notice has to be replaced by "done".
     */
    fun gaveUp(network: Network) {
        synchronized(waiting) { auto.remove(network) }
    }

    private fun isValidated(network: Network) =
        cm?.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    /** After a login somebody else reported: check for ourselves, some portals need a moment. */
    private fun settle(network: Network, round: Int) {
        synchronized(waiting) { if (network !in open || network in used) return }
        if (isValidated(network) || cm?.getNetworkCapabilities(network) == null) return
        if (CaptiveProbe.surelyOpen(network)) return use(network)
        if (round == 0) PortalNet.recheck(ctx, network)
        if (round < SETTLE_ROUNDS) probes?.schedule({ settle(network, round + 1) }, 4, TimeUnit.SECONDS)
    }

    /** Our own check says open: into the tunnel now, whatever Android says so far. */
    private fun use(network: Network) {
        val news = synchronized(waiting) {
            if (network !in seen || network in waiting) return
            used.add(network)
        }
        if (news) {
            PortalLog.add(ctx, "Wi-Fi $network: open, using it without waiting for Android")
            PortalNet.recheck(ctx, network)
        }
        onAdmit(network) // again after a restart of the tunnel; no effect on a network in use
    }

    /**
     * Nothing comes over these Wi-Fi paths ([WifiStall]; null = over none, the tunnel is
     * down); [closed] = given up by the library. Has the login run out? Then it starts over.
     */
    fun stalled(names: Set<String>?, closed: Set<String> = emptySet()) {
        val now = SystemClock.elapsedRealtime()
        val due = synchronized(waiting) {
            carrying = if (names == null) emptySet() else carrying - names
            seen.keys.filter { n ->
                (names == null || pathName(n) in names) && n !in waiting &&
                    checkedAt[n].let { it == null || now - it >= RECHECK_MS }
            }.onEach { checkedAt[it] = now }
        }
        for (n in due) probes?.execute { checkStalled(n, pathName(n) in closed) }
    }

    /** The Wi-Fi paths in [names] carry traffic (again); others keep their reason. */
    fun working(names: Set<String>) = synchronized(waiting) {
        val cleared = verdict.keys.removeAll { pathName(it) in names }
        if (cleared || carrying != names) {
            carrying = names
            publish()
        }
    }

    private fun pathName(n: Network) = NetworkMonitor.networkName(n, PathType.WIFI)

    private fun checkStalled(network: Network, closed: Boolean) {
        val r = CaptiveProbe.run(network)
        val now = SystemClock.elapsedRealtime()
        var renew = false
        synchronized(waiting) {
            // gone, already in hand, or the path recovered during the check
            if (network !in seen || network in waiting || pathName(network) in carrying) return
            val found = when (r) {
                is CaptiveProbe.Result.Portal -> null
                CaptiveProbe.Result.Open -> WifiReason.NO_SERVER
                CaptiveProbe.Result.Unknown -> WifiReason.NO_INTERNET
            }
            if (found == null || verdict[network] != found) {
                PortalLog.add(ctx, "Wi-Fi $network: nothing comes over it, own check says ${CaptiveProbe.describe(r)}")
            }
            if (r is CaptiveProbe.Result.Portal) {
                open.remove(network)
                verdict.remove(network)
                loginNeeded(network, r.url)
            } else {
                verdict[network] = found!!
                // each new path costs an ID of the connection, so not often
                renew = closed && r == CaptiveProbe.Result.Open &&
                    renewedAt[network].let { it == null || now - it >= RENEW_MS }
                if (renew) renewedAt[network] = now
            }
            publish()
        }
        // e.g. the tunnel was not up yet when the first check found it open
        if (r == CaptiveProbe.Result.Open && !isValidated(network) && CaptiveProbe.surelyOpen(network)) use(network)
        if (renew) {
            PortalLog.add(ctx, "Wi-Fi $network: trying the tunnel over it again")
            onRenew(network)
        }
    }

    /** Caller holds [waiting]. Several Wi-Fi networks at once are rare: the first with a reason counts. */
    private fun publish() {
        _reason.value = seen.entries.firstNotNullOfOrNull { (n, android) ->
            when {
                pathName(n) in carrying -> null
                n in waiting -> WifiReason.LOGIN
                n in verdict -> verdict[n]
                android != "validated" -> WifiReason.CHECKING
                else -> null
            }
        }
    }

    /**
     * While a login is due: is the Wi-Fi open by now? However the login happened (our
     * page, already closed again, Android's, a browser) – nobody else would tell us.
     */
    private fun watchLogin(network: Network, sinceS: Long) {
        synchronized(waiting) { if (network !in waiting) return }
        if (CaptiveProbe.surelyOpen(network)) {
            val byItself = synchronized(waiting) { network in auto }
            loggedIn(network, sure = true)
            if (!byItself) WifiLoginNotice.done(ctx, auto = false)
            return
        }
        val next = if (sinceS < 60) 2L else if (sinceS < 180) 5L else if (sinceS < 1800) 30L else 120L
        probes?.schedule({ watchLogin(network, sinceS + next) }, next, TimeUnit.SECONDS)
    }

    private fun scheduleProbe(network: Network, attempt: Int, validated: Boolean) {
        val delay = probeDelayS(attempt, validated) ?: return
        probes?.schedule({ probe(network, attempt) }, delay, TimeUnit.SECONDS)
    }

    private fun probe(network: Network, attempt: Int) {
        synchronized(waiting) {
            if (network !in probed || network in waiting) return
        }
        val r = CaptiveProbe.run(network)
        Log.i("WifiLogin", "own portal check: $r")
        PortalLog.add(ctx, "Wi-Fi $network: own check says ${CaptiveProbe.describe(r)}")
        if (r is CaptiveProbe.Result.Portal) {
            synchronized(waiting) {
                if (network in probed) loginNeeded(network, r.url)
                publish()
            }
            return
        }
        val accepted = isValidated(network) ||
            (r == CaptiveProbe.Result.Open && CaptiveProbe.surelyOpen(network)).also { if (it) use(network) }
        scheduleProbe(network, attempt + 1, accepted)
    }

    /** The tunnel starts anew and only knows validated networks: tell it about the others. */
    private fun useAgain() {
        val nets = synchronized(waiting) { used.toList() }
        for (n in nets) probes?.execute { if (CaptiveProbe.surelyOpen(n)) use(n) }
    }

    /** Caller holds [waiting]. url = where the portal answered (own check), null = Android's. */
    private fun loginNeeded(network: Network, url: String?) {
        if (!waiting.add(network)) return
        if (url != null) own += network
        PortalLog.add(ctx, "Wi-Fi $network: login needed" + (url?.let { " ($it)" } ?: ""))
        probes?.schedule({ watchLogin(network, 3) }, 3, TimeUnit.SECONDS)
        if (WifiLoginPrefs.autoAccept(ctx)) {
            auto += network
            startPortal(ctx, network, url)
        } else {
            WifiLoginNotice.needed(ctx, network, url)
        }
    }

    fun start() {
        if (registered) return useAgain()
        if (cm == null) return
        WifiLoginNotice.createChannel(ctx)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            probes = Executors.newSingleThreadScheduledExecutor()
            cm.registerNetworkCallback(req, callback)
            registered = true
            running = this
        } catch (e: Exception) {
            Log.w("WifiLogin", "watch failed: $e")
        }
    }

    fun stop() {
        if (!registered) return
        try {
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        registered = false
        if (running === this) running = null
        probes?.shutdownNow()
        probes = null
        synchronized(waiting) {
            waiting.clear()
            auto.clear()
            probed.clear()
            own.clear()
            open.clear()
            used.clear()
            seen.clear()
            verdict.clear()
            checkedAt.clear()
            renewedAt.clear()
            carrying = emptySet()
            publish()
        }
        WifiLoginNotice.cancel(ctx)
    }

    companion object {
        /** The watcher of the running VPN service (main process). */
        @Volatile
        var running: WifiLoginWatcher? = null
            private set

        private val _reason = MutableStateFlow<WifiReason?>(null)

        /** Why the connected Wi-Fi is not used; null = nothing to say. */
        val reason: StateFlow<WifiReason?> = _reason.asStateFlow()

        private const val RECHECK_MS = 60_000L
        private const val RENEW_MS = 5 * 60_000L
        private const val SETTLE_ROUNDS = 5
        private val PROBE_DELAYS_S = listOf(1L, 3L, 8L, 18L)
        private const val PROBE_LATER_S = 60L
        private const val PROBES_LATER = 10

        /**
         * Wait before our own check number [attempt] of a new Wi-Fi; null = enough. One that
         * is not [accepted] by anybody is asked for longer, it may only just come online.
         */
        internal fun probeDelayS(attempt: Int, accepted: Boolean): Long? =
            PROBE_DELAYS_S.getOrNull(attempt)
                ?: PROBE_LATER_S.takeIf { !accepted && attempt < PROBE_DELAYS_S.size + PROBES_LATER }

        /** The Wi-Fi network now, for "Open Wi-Fi login page" in the app. */
        fun currentWifi(ctx: Context): Network? {
            val cm = ctx.getSystemService<ConnectivityManager>() ?: return null
            @Suppress("DEPRECATION")
            return cm.allNetworks.firstOrNull { n ->
                // the VPN also reports Wi-Fi as a transport when it runs over it
                val caps = cm.getNetworkCapabilities(n)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }

        fun openLoginPage(ctx: Context): Boolean {
            val net = currentWifi(ctx) ?: return false
            ctx.startActivity(
                Intent(ctx, PortalActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(PortalService.EXTRA_NETWORK, net),
            )
            return true
        }

        fun startPortal(ctx: Context, network: Network, url: String?) {
            try {
                ctx.startService(
                    Intent(ctx, PortalService::class.java)
                        .putExtra(PortalService.EXTRA_NETWORK, network)
                        .putExtra(PortalService.EXTRA_URL, url)
                        .putExtra(PortalService.EXTRA_HOSTS, WifiLoginPrefs.hosts(ctx).toTypedArray()),
                )
            } catch (e: Exception) {
                Log.w("WifiLogin", "auto-accept not started: $e")
                PortalLog.add(ctx, "auto-login could not start: $e")
                WifiLoginNotice.needed(ctx, network, url)
            }
        }
    }
}
