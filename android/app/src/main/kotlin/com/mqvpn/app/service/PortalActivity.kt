// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.annotation.SuppressLint
import android.app.Activity
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.getSystemService
import java.util.concurrent.Executors

/**
 * The Wi-Fi login page by hand, shown by mqvpn itself (process ":portal", bound to the
 * Wi-Fi). Needed when Android saw no portal – then its own "Sign in to network" page
 * never comes, and a browser would go through the VPN and never see the login page.
 * Closes by itself once the check pages come through.
 */
class PortalActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val checker = Executors.newSingleThreadExecutor()
    private var web: WebView? = null
    private var network: Network? = null
    private var closed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Wi-Fi login"
        val net = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK, Network::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(PortalService.EXTRA_NETWORK)
        }
        val cm = getSystemService<ConnectivityManager>()
        if (net == null || cm == null || !cm.bindProcessToNetwork(net)) {
            finish()
            return
        }
        network = net
        PortalService.webViewDir()
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            loadUrl(intent.getStringExtra(PortalService.EXTRA_URL) ?: CaptiveProbe.START_URL)
        }
        setContentView(web)
        main.postDelayed(::poll, 4000)
    }

    private fun poll() {
        if (closed) return
        val net = network ?: return
        checker.execute {
            val open = CaptiveProbe.run(net) == CaptiveProbe.Result.Open
            main.post {
                if (closed) return@post
                if (open) {
                    WifiLoginNotice.done(this, auto = false)
                    finish()
                } else {
                    main.postDelayed(::poll, 3000)
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onDestroy() {
        closed = true
        main.removeCallbacksAndMessages(null)
        checker.shutdownNow()
        web?.destroy()
        web = null
        getSystemService<ConnectivityManager>()?.bindProcessToNetwork(null)
        super.onDestroy()
    }
}
