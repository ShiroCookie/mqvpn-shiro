// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Network
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The Wi-Fi login page by hand, shown by mqvpn itself (process ":portal", bound to the
 * Wi-Fi). Needed when Android saw no portal – then its own "Sign in to network" page
 * never comes, and a browser would go through the VPN and never see the login page.
 *
 * Learning mode: assets/portal_record.js reports each click (never what is typed).
 * When the login works, mqvpn offers to do the same clicks by itself next time
 * (PortalRecipes, replayed by PortalService). Closes by itself once the check pages
 * come through.
 */
class PortalActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val checker = Executors.newSingleThreadExecutor()
    private var web: WebView? = null
    private var network: Network? = null
    private var closed = false
    private var sawPortal = false
    private var firstCheck = true
    private val steps = mutableListOf<PortalStep>()
    private var typed = false
    private var site: String? = null
    private var address: TextView? = null
    /** Host of the page shown, for the address line and for learned clicks. */
    private var pageHost: String? = null
    /** Hosts the page itself was on (not its fonts, images …). */
    private val pageHosts = mutableSetOf<String>()

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Wi-Fi login"
        val net = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK, Network::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK)
        }
        if (net == null || !PortalNet.acquire(this, this, net)) {
            PortalLog.add(this, "login page: no Wi-Fi to open it on")
            finish()
            return
        }
        network = net
        // closed before the login was noticed, now opened again: the clicks still count
        kept?.takeIf { it.network == net }?.let {
            steps += it.steps
            typed = it.typed
            site = it.site
            sawPortal = it.steps.isNotEmpty()
        }
        kept = null
        // by hand now: a running auto-login must not press buttons at the same time
        stopService(Intent(this, PortalService::class.java))
        PortalService.webViewDir()
        val record = PortalNet.script(this, "portal_record.js")
        web = WebView(this).apply {
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(Learn(), "MqvpnLearn")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    Uri.parse(url).host?.let { pageHosts += it.lowercase() }
                    showAddress(url)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    if (request.isForMainFrame) request.url.host?.let { pageHosts += it.lowercase() }
                    return request.url.scheme !in setOf("http", "https") // app links: ignore
                }

                override fun onPageFinished(view: WebView, url: String) {
                    val host = Uri.parse(url).host?.lowercase() ?: return
                    PortalLog.add(this@PortalActivity, "  page $host")
                    view.evaluateJavascript(record, null)
                    main.postDelayed({ if (web === view) PortalNet.describePage(this@PortalActivity, view) }, 1500)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: android.webkit.WebResourceRequest,
                    error: android.webkit.WebResourceError,
                ) {
                    if (request.isForMainFrame) {
                        PortalLog.add(this@PortalActivity, "  load error ${request.url.host}: ${error.description}")
                    }
                }

                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) =
                    askCertificate(handler, error)
            }
        }
        // Android 15+ draws under the bars and the keyboard: keep the page's buttons clear of them
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (8 * resources.displayMetrics.density).toInt()
                address = TextView(context).apply {
                    setPadding(2 * pad, pad, 2 * pad, pad)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.START // the end of a host counts
                }
                addView(address)
                addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                    val i = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                            WindowInsetsCompat.Type.ime(),
                    )
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                    WindowInsetsCompat.CONSUMED
                }
            },
        )
        Toast.makeText(this, "Log in as usual – mqvpn can remember the clicks for next time", Toast.LENGTH_LONG).show()
        openPortal(net, intent.getStringExtra(PortalService.EXTRA_URL))
    }

    /** Whose page this is, and whether others on the Wi-Fi can read along. */
    private fun showAddress(url: String) {
        val u = Uri.parse(url)
        val host = u.host?.lowercase() ?: return
        pageHost = host
        address?.text = if (u.scheme == "https") host else "Not encrypted · $host"
    }

    /** Known portal address, else ask all check pages: Google's alone may come through (then: a blank page). */
    private fun openPortal(net: Network, known: String?) {
        PortalNet.privateDns(this, net)?.let {
            PortalLog.add(this, "  note: private DNS is set to $it")
            Toast.makeText(this, "Private DNS \"$it\" may block the login page (Android settings)", Toast.LENGTH_LONG).show()
        }
        checker.execute {
            val r = if (known == null) CaptiveProbe.run(net) else null
            main.post {
                if (closed) return@post
                val url = known ?: (r as? CaptiveProbe.Result.Portal)?.url ?: CaptiveProbe.START_URL
                PortalLog.add(
                    this,
                    "login page opened by hand ($url)" + (r?.let { ", own check says ${CaptiveProbe.describe(it)}" } ?: ""),
                )
                if (r == CaptiveProbe.Result.Open) {
                    // maybe logged in just now: the main process decides whether that is news
                    PortalNet.loggedIn(this, net)
                    web?.loadData("<h3>No login page</h3><p>This Wi-Fi lets everything through right now.</p>", "text/html", "utf-8")
                } else {
                    Uri.parse(url).host?.let { pageHosts += it.lowercase() }
                    web?.loadUrl(url)
                }
                main.postDelayed(::poll, 2000)
            }
        }
    }

    /** Hotspots often have broken certificates; like Android's own login page: ask, never silently. */
    private fun askCertificate(handler: SslErrorHandler, error: SslError) {
        val host = Uri.parse(error.url).host?.lowercase()
        PortalLog.add(this, "  bad certificate on $host (${error.primaryError})")
        // fonts, trackers … from elsewhere are caught by the hotspot too: don't ask for each
        if (isFinishing || host !in pageHosts) return handler.cancel()
        AlertDialog.Builder(this)
            .setTitle("Certificate problem")
            .setMessage("The login page on $host can't prove who it is. Only go on if you don't enter a password there.")
            .setPositiveButton("Continue anyway") { _, _ -> handler.proceed() }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    /** Called from the page's JavaScript (a WebView thread). */
    private inner class Learn {
        @JavascriptInterface
        fun click(host: String, json: String) {
            val said = try {
                PortalStep.fromJson(host.lowercase(), JSONObject(json))
            } catch (_: Exception) {
                return
            }
            main.post {
                // the page calls this: it must not name another site than its own
                val from = host.lowercase().takeIf { it in pageHosts } ?: pageHost ?: return@post
                val step = said.copy(host = from)
                if (steps.size >= MAX_STEPS) return@post
                steps += step
                sawPortal = true
                if (site == null && !PortalService.isCheckHost(step.host)) site = WifiLoginPrefs.approvable(step.host)
                PortalLog.add(this@PortalActivity, "  learned: ${step.describe()} on ${step.host}")
            }
        }

        @JavascriptInterface
        fun typed(host: String) {
            main.post {
                if (!typed) PortalLog.add(this@PortalActivity, "  something typed on $host – not repeatable")
                typed = true
            }
        }
    }

    private fun poll() {
        if (closed) return
        val net = network ?: return
        checker.execute {
            val open = CaptiveProbe.run(net) == CaptiveProbe.Result.Open
            main.post {
                if (closed) return@post
                if (firstCheck) {
                    firstCheck = false
                    if (!open) sawPortal = true
                    else Toast.makeText(this, "This Wi-Fi lets everything through right now", Toast.LENGTH_SHORT).show()
                }
                if (open && sawPortal) loggedIn() else main.postDelayed(::poll, 2500)
            }
        }
    }

    private fun loggedIn() {
        closed = true
        PortalLog.add(this, "login page: Wi-Fi open now")
        PortalNet.loggedIn(this, network)
        WifiLoginNotice.done(this, auto = false)
        val learned = PortalRecipes.tidy(steps)
        val where = site ?: learned.firstOrNull()?.host?.let(WifiLoginPrefs::approvable)
        if (learned.isEmpty() || where == null || isFinishing) return finish()
        if (typed) {
            Toast.makeText(this, "This login needs typing – mqvpn can't do it alone", Toast.LENGTH_LONG).show()
            return finish()
        }
        AlertDialog.Builder(this)
            .setTitle("Do this by itself next time?")
            .setMessage(
                "On $where mqvpn would:\n\n" + learned.joinToString("\n") { "• " + it.describe() } +
                    "\n\nIt only repeats these clicks – it never types anything.",
            )
            .setPositiveButton("Yes, automatically") { _, _ ->
                PortalRecipes.save(this, where, learned)
                PortalLog.add(this, "learned ${learned.size} step(s) for $where")
                Toast.makeText(this, "Learned – next time mqvpn logs in on $where", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton("No") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        val net = network
        if (!closed && net != null && steps.isNotEmpty()) kept = Kept(net, steps.toList(), typed, site)
        closed = true
        main.removeCallbacksAndMessages(null)
        checker.shutdownNow()
        web?.destroy()
        web = null
        PortalNet.release(this, this)
        super.onDestroy()
    }

    private class Kept(val network: Network, val steps: List<PortalStep>, val typed: Boolean, val site: String?)

    private companion object {
        /** Clicks of a page closed before its login was noticed. */
        var kept: Kept? = null

        /** More clicks than any login needs; a page can report them by itself. */
        const val MAX_STEPS = 40
    }
}
