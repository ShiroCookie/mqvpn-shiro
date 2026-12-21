package com.mqvpn.app.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.getSystemService
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Accepts the terms on a Wi-Fi login page by itself – only for portals the user
 * approved (WifiLoginPrefs). Runs in its own process (":portal"), bound to the Wi-Fi
 * network, so the page loads over the hotel/train Wi-Fi and the rest of the app
 * (tunnel, hotspot proxy) is untouched. A hidden WebView loads the portal and runs
 * assets/portal_accept.js, which ticks terms boxes and presses the accept button but
 * never types anything; clicks learned in PortalActivity (PortalRecipes) are replayed
 * instead where there are some. Success = the check pages come through.
 */
class PortalService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var network: Network? = null
    private var hosts: List<String> = emptyList()
    private var steps = 0
    private var portalHost: String? = null
    private var startUrl: String? = null
    private var clicked = false
    private var finished = true
    /** Learned clicks for this portal (PortalRecipes) and how far they got. */
    private var recipe: List<PortalStep>? = null
    private var cursor = 0
    private var pageSeq = 0
    private val checker = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        webViewDir()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val net = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_NETWORK, Network::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_NETWORK)
        }
        if (net == null || !finished) return START_NOT_STICKY
        start(net, intent?.getStringExtra(EXTRA_URL), intent?.getStringArrayExtra(EXTRA_HOSTS)?.toList().orEmpty())
        return START_NOT_STICKY
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(net: Network, url: String?, allowed: List<String>) {
        val cm = getSystemService<ConnectivityManager>() ?: return stopSelf()
        if (!cm.bindProcessToNetwork(net)) {
            Log.w(TAG, "cannot use the Wi-Fi network")
            return stopSelf()
        }
        network = net
        hosts = allowed
        steps = 0
        portalHost = null
        startUrl = url
        clicked = false
        recipe = null
        cursor = 0
        finished = false
        PortalLog.add(this, "auto-login started (${url ?: "Android's portal check"})")
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // let scripts on the page settle before looking at it
                    val seq = ++pageSeq
                    main.postDelayed({ if (seq == pageSeq) onPage(url) }, 1500)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                    error: android.webkit.WebResourceError,
                ) {
                    if (request.isForMainFrame) {
                        PortalLog.add(this@PortalService, "  load error ${request.url.host}: ${error.description}")
                    }
                }
            }
            loadUrl(url ?: CaptiveProbe.START_URL)
        }
        main.postDelayed(::poll, 1000)
        main.postDelayed({ finish(ok = false, why = "no answer within ${TIMEOUT_MS / 1000} s") }, TIMEOUT_MS)
    }

    private fun onPage(url: String) {
        if (finished) return
        val host = Uri.parse(url).host?.lowercase() ?: return
        PortalLog.add(this, "  page $host")
        if (isCheckHost(host)) {
            // Either not redirected (yet), or the portal answers in place of the check
            // page (DNS points it at the portal): then its page is the login page.
            web?.evaluateJavascript(IN_PLACE_JS) { raw ->
                if (!finished && raw == "true") {
                    PortalLog.add(this, "  portal answers in place on $host")
                    handle(host)
                }
            }
            return
        }
        handle(host)
    }

    private fun handle(host: String) {
        if (portalHost == null) portalHost = host
        val learned = recipe ?: PortalRecipes.find(this, host)?.second?.also {
            recipe = it
            PortalLog.add(this, "  using ${it.size} learned step(s)")
        }
        if (learned != null) return replay(host, learned)
        if (!WifiLoginPrefs.matches(hosts, host)) {
            // not approved: ask the user once, with "always accept on <host>"
            PortalLog.add(this, "  $host not approved – asking")
            WifiLoginNotice.askConsent(this, network!!, host, startUrl)
            return finish(ok = null)
        }
        if (++steps > MAX_STEPS) return
        val js = assets.open("portal_accept.js").bufferedReader().use { it.readText() }
        web?.evaluateJavascript(js) { raw ->
            val r = try {
                JSONObject(JSONTokener(raw).nextValue() as String)
            } catch (e: Exception) {
                null
            }
            PortalLog.add(this, "  script on $host: ${r?.optString("action") ?: "error"} ${r?.optString("detail").orEmpty()}")
            when (r?.optString("action")) {
                "clicked" -> {
                    clicked = true
                    WifiLoginNotice.working(this, host)
                    Log.i(TAG, "$host: pressed \"${r.optString("detail")}\"")
                }
                "needs_input" -> finish(ok = false, why = "the page wants an entry (${r.optString("detail")})")
                else -> if (steps == 1) finish(ok = false, why = "no accept button found")
            }
        }
    }

    /** Next learned steps on this page; a button that loads no new page is retried. */
    private fun replay(host: String, learned: List<PortalStep>) {
        if (cursor >= learned.size) return
        if (++steps > MAX_STEPS + learned.size) return
        val todo = JSONArray(learned.drop(cursor).map { it.toJson() })
        val js = REPLAY_JS ?: assets.open("portal_replay.js").bufferedReader().use { it.readText() }.also { REPLAY_JS = it }
        val seq = pageSeq
        web?.evaluateJavascript(js.replace("__STEPS__", todo.toString())) { raw ->
            val done = try {
                JSONObject(JSONTokener(raw).nextValue() as String).optInt("done")
            } catch (_: Exception) {
                0
            }
            if (finished) return@evaluateJavascript
            PortalLog.add(this, "  learned steps on $host: $done of ${learned.size - cursor} done")
            if (done == 0) {
                if (!clicked) finish(ok = false, why = "the learned button is not on the page any more")
                return@evaluateJavascript
            }
            cursor += done
            clicked = true
            WifiLoginNotice.working(this, host)
            // a button that stays on the same page: go on after a moment
            if (cursor < learned.size) main.postDelayed({ if (seq == pageSeq && !finished) replay(host, learned) }, 2500)
        }
    }

    /**
     * Done = the check pages come through again. Android's VALIDATED is not enough: for
     * portals only our own check saw, Android called the Wi-Fi validated all along.
     */
    private fun poll() {
        if (finished) return
        val net = network
        val caps = net?.let { getSystemService<ConnectivityManager>()?.getNetworkCapabilities(it) }
        if (caps == null) return finish(ok = false, why = "Wi-Fi gone")
        if (!clicked) {
            main.postDelayed(::poll, 1000)
            return
        }
        checker.execute {
            val open = CaptiveProbe.run(net) == CaptiveProbe.Result.Open
            main.post {
                if (open) finish(ok = true) else if (!finished) main.postDelayed(::poll, 1500)
            }
        }
    }

    /** ok = null: stopped without trying (consent asked). */
    private fun finish(ok: Boolean?, why: String = "") {
        if (finished) return
        finished = true
        main.removeCallbacksAndMessages(null)
        val host = portalHost ?: "Wi-Fi"
        PortalLog.add(this, "auto-login " + when (ok) { true -> "done"; false -> "failed: $why"; null -> "stopped" })
        when (ok) {
            true -> WifiLoginNotice.done(this, auto = true, host = host)
            false -> {
                Log.w(TAG, "$host: $why")
                WifiLoginNotice.manual(this, network, startUrl, host, why)
            }
            null -> {}
        }
        web?.destroy()
        web = null
        getSystemService<ConnectivityManager>()?.bindProcessToNetwork(null)
        stopSelf()
    }

    override fun onDestroy() {
        finish(ok = null)
        checker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PortalService"
        const val EXTRA_NETWORK = "network"
        const val EXTRA_HOSTS = "hosts"
        /** WebView in a second process needs its own data directory (once per process). */
        fun webViewDir() {
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    WebView.setDataDirectorySuffix("portal")
                } catch (_: IllegalStateException) {
                }
            }
        }

        /** Where the portal answered (own check); null = Android's check page. */
        const val EXTRA_URL = "url"

        /** The check pages themselves: a portal either redirects away or rewrites them in place. */
        fun isCheckHost(host: String) = host == "connectivitycheck.gstatic.com" ||
            host == "captive.apple.com" || host == "detectportal.firefox.com"
        private const val MAX_STEPS = 4
        private var REPLAY_JS: String? = null

        /** True when a check page shows something else (a portal answering in its place). */
        private const val IN_PLACE_JS =
            "(function(){var t=(document.body&&document.body.innerText||'').trim();" +
                "return t.length>0&&!/^success$/i.test(t)&&!/<TITLE>Success/i.test(document.documentElement.outerHTML)" +
                "&&document.querySelectorAll('a,button,input,form').length>0;})()"
        private const val TIMEOUT_MS = 45_000L
    }
}
