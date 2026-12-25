// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class LinkState(val phase: Phase = Phase.OFF, val gateway: String? = null, val session: Int = 0)

/**
 * Runs while "Connect automatically" is on or a manual connection exists. Sleeps
 * between network callbacks, screen-on and the few retries [Connector] asks for:
 * no wakelock, no alarm (a retry that falls into standby waits for the next wake-up).
 */
class ConnectService : Service() {
    // not Main.immediate: results must arrive after on() has worked off its actions
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val connector = Connector()
    private lateinit var store: Store
    private lateinit var vpn: Vpn
    private lateinit var cm: ConnectivityManager
    private var tunnelJob: Job? = null
    private var retryJob: Job? = null
    private var watchJob: Job? = null
    private var screenOn = true
    private var lastStartId = 0

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
            on(Event.Network(network.networkHandle, defaultGateway(lp.routes.map { it.destination.prefixLength to it.gateway })))

        override fun onLost(network: Network) = on(Event.NetworkLost(network.networkHandle))
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action == Intent.ACTION_SCREEN_ON
            if (screenOn) on(Event.Wake(opened = false)) else watch()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        vpn = Vpn.get(this)
        vpn.onKilled = { on(Event.Killed) }
        cm = getSystemService(ConnectivityManager::class.java)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW))
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        // NOT_VPN is part of every new request: our own tunnel is never reported here
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET) // USB tethering
        if (Build.VERSION.SDK_INT >= 31) req.addTransportType(NetworkCapabilities.TRANSPORT_USB)
        cm.registerNetworkCallback(req.build(), networks, Handler(Looper.getMainLooper()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION, notification())
        }
        when (intent?.action) {
            CONNECT -> on(Event.Auto(store.auto), Event.Connect)
            DISCONNECT -> on(Event.Auto(store.auto), Event.Disconnect)
            NEW_CONFIG -> on(Event.Auto(store.auto), Event.NewConfig)
            OPENED -> on(Event.Auto(store.auto), Event.Wake(opened = true))
            else -> on(Event.Auto(store.auto)) // SYNC, boot, or restarted by Android
        }
        return if (connector.finished) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        cm.unregisterNetworkCallback(networks)
        unregisterReceiver(screen)
        vpn.onKilled = {}
        scope.cancel()
        CoroutineScope(Dispatchers.Default).launch { vpn.down() }
        super.onDestroy()
    }

    private fun on(vararg events: Event) {
        for (e in events) connector.on(e).forEach(::run)
        val s = LinkState(connector.phase, connector.gateway, connector.attempt)
        if (s != state.value) {
            Log.i(TAG, "${s.phase}")
            state.value = s
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
        }
        watch()
        if (connector.finished) {
            // say why it is over if it was not the user
            stopForeground(if (connector.phase == Phase.OFF) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
            stopSelf(lastStartId) // not if another start is already on its way
        }
    }

    private fun run(a: Action) {
        when (a) {
            Action.CancelRetry -> retryJob?.cancel()
            is Action.RetryIn -> {
                retryJob?.cancel()
                retryJob = scope.launch {
                    delay(a.ms)
                    on(Event.RetryDue)
                }
            }
            Action.Down -> tunnel { vpn.down() }
            is Action.StartProbe -> tunnel {
                val r = config()?.let { vpn.probe(it.probe(a.gateway, packageName), a.takeOver) } ?: Probe.NOBODY
                on(Event.Probed(a.attempt, r))
            }
            is Action.StartFull -> tunnel {
                val ok = config()?.let { vpn.full(it.full(a.gateway)) } ?: false
                on(Event.FullUp(a.attempt, ok))
            }
        }
    }

    private fun config() = runCatching { PhoneConfig.parse(store.config.orEmpty()) }.getOrNull()

    /** One tunnel job at a time; a new one ends the old one first. */
    private fun tunnel(block: suspend () -> Unit) {
        val old = tunnelJob
        tunnelJob = scope.launch {
            old?.cancelAndJoin()
            block()
        }
    }

    /**
     * While connected and the screen is on: does the phone still answer? Received traffic
     * is proof enough, only an idle tunnel gets a ping. Nothing runs with the screen off.
     */
    private fun watch() {
        if (!connector.linked || !screenOn) {
            watchJob?.cancel()
            watchJob = null
        } else if (watchJob == null) {
            watchJob = scope.launch {
                var rx = 0L
                while (true) {
                    val now = vpn.stats()?.rx ?: 0
                    val answers = now > rx || vpn.ping(5000) != null
                    rx = vpn.stats()?.rx ?: 0
                    on(Event.PhoneAnswers(answers))
                    delay(WATCH_MS)
                }
            }
        }
    }

    private fun notification(): Notification {
        val s = LinkState(connector.phase, connector.gateway)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle(title(s.phase))
            .setContentText(detail(s))
            .setStyle(Notification.BigTextStyle().bigText(detail(s)))
            .setOngoing(!connector.finished)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        if (connector.linked) {
            val i = PendingIntent.getService(this, 1, intent(this, DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Disconnect", i).build())
        }
        return b.build()
    }

    companion object {
        private const val TAG = "mqvpnConnect"
        private const val CHANNEL = "connection"
        private const val NOTIFICATION = 1
        private const val WATCH_MS = 30_000L

        const val SYNC = "sync"
        const val CONNECT = "connect"
        const val DISCONNECT = "disconnect"
        const val NEW_CONFIG = "config"
        const val OPENED = "opened"

        private val state = MutableStateFlow(LinkState())
        val link: StateFlow<LinkState> = state

        private fun intent(ctx: Context, action: String) = Intent(ctx, ConnectService::class.java).setAction(action)

        /** From the open app or after boot. */
        fun send(ctx: Context, action: String) {
            ctx.startForegroundService(intent(ctx, action))
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Store(context).auto) ConnectService.send(context, ConnectService.SYNC)
    }
}

fun title(p: Phase): String = when (p) {
    Phase.OFF -> "Off"
    Phase.NO_NETWORK -> "Waiting for the phone's hotspot"
    Phase.SEARCHING -> "Looking for the phone"
    Phase.WAITING, Phase.NOT_FOUND -> "Phone not found"
    Phase.CONNECTED -> "Connected through the phone"
    Phase.SILENT -> "The phone does not answer"
    Phase.PAUSED -> "Disconnected"
    Phase.OTHER_VPN -> "Another VPN is active"
    Phase.STOPPED -> "Stopped by another VPN or Android"
    Phase.NO_CONSENT -> "VPN permission needed"
}

fun detail(s: LinkState): String = when (s.phase) {
    Phase.OFF -> "Not connecting"
    Phase.NO_NETWORK -> "Connects when Wi-Fi or USB tethering comes up"
    Phase.SEARCHING -> "Asking ${s.gateway}"
    Phase.WAITING -> "No mqvpn on this network, trying again soon"
    Phase.NOT_FOUND -> "No mqvpn on this network, which is used normally. Next look: another network, screen on, or opening the app"
    Phase.CONNECTED -> "All traffic goes through the phone (${s.gateway})"
    Phase.SILENT -> "Is mqvpn running there? The tunnel stays up, so nothing goes past it. Disconnect to use the network directly"
    Phase.PAUSED -> "Connects again on another network or with Connect"
    Phase.OTHER_VPN -> "It is left alone"
    Phase.STOPPED -> "Stays off until you tap Connect"
    Phase.NO_CONSENT -> "Open the app and tap Connect"
}
