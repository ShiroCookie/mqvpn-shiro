package com.mqvpn.app.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.SslErrorHandler
import android.webkit.WebSettings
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
    /** Hosts the page itself was on (not its fonts, images …). */
    private val pageHosts = mutableSetOf<String>()
    /** Looks at a page that found nothing to press (yet), and failed page loads. */
    private var misses = 0
    private var loadErrors = 0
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
        if (!PortalNet.acquire(this, this, net)) {
            PortalLog.add(this, "auto-login: cannot use the Wi-Fi network")
            return stopSelf()
        }
        network = net
        hosts = allowed
        steps = 0
        misses = 0
        loadErrors = 0
        portalHost = null
        startUrl = url
        clicked = false
        recipe = null
        cursor = 0
        finished = false
        pageHosts.clear()
        PortalLog.add(this, "auto-login started (${url ?: "Android's portal check"})")
        web = WebView(this).apply {
            // Never attached to a window: without a size the page is 0 px wide, and
            // full-width buttons count as invisible.
            val dm = resources.displayMetrics
            val w = maxOf(dm.widthPixels, 720)
            val h = maxOf(dm.heightPixels, 1280)
            measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, w, h)
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                private var failed = false

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    failed = false
                    Uri.parse(url).host?.let { pageHosts += it.lowercase() }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    if (request.isForMainFrame) request.url.host?.let { pageHosts += it.lowercase() }
                    return request.url.scheme !in setOf("http", "https") // app links: ignore
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (failed) return // the browser's own error page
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
                        failed = true
                        PortalLog.add(this@PortalService, "  load error ${request.url.host}: ${error.description}")
                        // right after joining, the Wi-Fi is often not ready yet
                        if (!clicked && ++loadErrors <= MAX_LOAD_ERRORS) {
                            main.postDelayed({ if (!finished) web?.loadUrl(startUrl ?: CaptiveProbe.START_URL) }, 4000)
                        }
                    }
                }

                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                    val host = Uri.parse(error.url).host?.lowercase()
                    PortalLog.add(this@PortalService, "  bad certificate on $host (${error.primaryError})")
                    handler.cancel()
                    // fonts, trackers … from elsewhere are caught by the hotspot too: only the page counts
                    if (host in pageHosts) main.post { finish(ok = false, why = "the login page has an invalid certificate") }
                }
            }
        }
        openPortal(net, url)
        main.postDelayed(::poll, 1000)
        main.postDelayed({ finish(ok = false, why = noAnswer(net)) }, TIMEOUT_MS)
    }

    /** Without a portal address (Android found it): ask all check pages, Google's alone may come through. */
    private fun openPortal(net: Network, known: String?) {
        PortalNet.privateDns(this, net)?.let { PortalLog.add(this, "  note: private DNS is set to $it") }
        checker.execute {
            val r = if (known == null) CaptiveProbe.run(net) else null
            main.post {
                if (finished) return@post
                if (r != null) PortalLog.add(this, "  own check says ${CaptiveProbe.describe(r)}")
                if (r == CaptiveProbe.Result.Open) {
                    PortalNet.recheck(this, net) // logged in already; Android just has not noticed
                    return@post finish(ok = null)
                }
                startUrl = known ?: (r as? CaptiveProbe.Result.Portal)?.url
                val url = startUrl ?: CaptiveProbe.START_URL
                Uri.parse(url).host?.let { pageHosts += it.lowercase() }
                web?.loadUrl(url)
            }
        }
    }

    private fun onPage(url: String) {
        if (finished) return
        val host = Uri.parse(url).host?.lowercase() ?: return
        PortalLog.add(this, "  page $host")
        web?.let { PortalNet.describePage(this, it) }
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
        if (finished) return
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
        val seq = pageSeq
        // script-built pages show the next button without loading a new page
        val goOn = { main.postDelayed({ if (seq == pageSeq && !finished) handle(host) }, 3000) }
        val js = PortalNet.script(this, "portal_accept.js")
        web?.evaluateJavascript(js) { raw ->
            if (finished) return@evaluateJavascript
            val r = try {
                JSONObject(JSONTokener(raw).nextValue() as String)
            } catch (e: Exception) {
                null
            }
            if (!clicked || r?.optString("action") == "clicked") PortalLog.add(this, "  script on $host: ${r?.optString("action") ?: "error"} ${r?.optString("detail").orEmpty()}")
            when (r?.optString("action")) {
                "clicked" -> {
                    clicked = true
                    WifiLoginNotice.working(this, host)
                    Log.i(TAG, "$host: pressed \"${r.optString("detail")}\"")
                    goOn()
                }
                "needs_input" -> finish(ok = false, why = "the page wants an entry (${r.optString("detail")})")
                else -> {
                    steps--
                    if (clicked) goOn() else lookAgain("no accept button found") { handle(host) }
                }
            }
        }
    }

    /** Next learned steps on this page; a button that loads no new page is retried. */
    private fun replay(host: String, learned: List<PortalStep>) {
        if (cursor >= learned.size) return
        if (++steps > MAX_STEPS + learned.size) return
        val todo = JSONArray(learned.drop(cursor).map { it.toJson() })
        val js = REPLAY_JS ?: PortalNet.script(this, "portal_replay.js").also { REPLAY_JS = it }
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
                steps--
                lookAgain("the learned button is not on the page any more") { replay(host, learned) }
                return@evaluateJavascript
            }
            cursor += done
            clicked = true
            WifiLoginNotice.working(this, host)
            // a button that stays on the same page: go on after a moment
            if (cursor < learned.size) main.postDelayed({ if (seq == pageSeq && !finished) replay(host, learned) }, 2500)
        }
    }

    private fun noAnswer(net: Network): String =
        "no answer within ${TIMEOUT_MS / 1000} s" +
            (PortalNet.privateDns(this, net)?.let { " (private DNS \"$it\" may block the login page)" } ?: "")

    /** Pages built by scripts show their button late: look a few more times before giving up. */
    private fun lookAgain(why: String, again: () -> Unit) {
        if (++misses >= MAX_MISSES) return finish(ok = false, why = why)
        val seq = pageSeq
        main.postDelayed({ if (seq == pageSeq && !finished) again() }, 2000)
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
        if (ok != true) PortalNet.gaveUp(this, network)
        PortalLog.add(this, "auto-login " + when (ok) { true -> "done"; false -> "failed: $why"; null -> "stopped" })
        when (ok) {
            true -> {
                PortalNet.loggedIn(this, network)
                WifiLoginNotice.done(this, auto = true, host = host)
            }
            false -> {
                Log.w(TAG, "$host: $why")
                WifiLoginNotice.manual(this, network, startUrl, host, why)
            }
            null -> {}
        }
        web?.destroy()
        web = null
        PortalNet.release(this, this)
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
        private const val MAX_STEPS = 6
        private const val MAX_MISSES = 5
        private const val MAX_LOAD_ERRORS = 4
        private var REPLAY_JS: String? = null

        /** True when a check page shows something else (a portal answering in its place). */
        private const val IN_PLACE_JS =
            "(function(){var t=(document.body&&document.body.innerText||'').trim();" +
                "return t.length>0&&!/^success$/i.test(t)&&!/<TITLE>Success/i.test(document.documentElement.outerHTML)" +
                "&&document.querySelectorAll('a,button,input,form').length>0;})()"
        private const val TIMEOUT_MS = 60_000L
    }
}
