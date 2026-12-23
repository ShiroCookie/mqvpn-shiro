// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.net.Network
import java.net.HttpURLConnection
import java.net.URL

/**
 * Our own captive-portal check. Android only checks Google's page, and some portals
 * (e.g. supermarket hotspots) let exactly that page through: Android then reports the
 * Wi-Fi as fine, no login notice appears, but everything else hits the login page.
 * So we also ask Apple's and Firefox's check pages, over the Wi-Fi itself.
 */
internal object CaptiveProbe {
    sealed class Result {
        object Open : Result()
        data class Portal(val url: String) : Result()
        object Unknown : Result()
    }

    private class Check(val url: String, val ok: (Int, String) -> Boolean)

    private val CHECKS = listOf(
        Check("http://connectivitycheck.gstatic.com/generate_204") { code, _ -> code == 204 },
        Check("http://captive.apple.com/hotspot-detect.html") { code, body -> code == 200 && "Success" in body },
        Check("http://detectportal.firefox.com/success.txt") { code, body -> code == 200 && body.startsWith("success") },
    )

    fun describe(r: Result): String = when (r) {
        Result.Open -> "open"
        Result.Unknown -> "no answer" + (lastError?.let { " ($it)" } ?: "")
        is Result.Portal -> "login page at ${r.url}"
    }

    /** First check URL – what the login WebView loads when no portal URL is known. */
    val START_URL: String get() = CHECKS.first().url

    /** One answer of a check page → open / portal / unknown (pure, unit-tested). */
    fun classify(url: String, code: Int, location: String?, body: String): Result {
        val check = CHECKS.firstOrNull { it.url == url } ?: return Result.Unknown
        if (check.ok(code, body)) return Result.Open
        if (code == 511) return Result.Portal(url) // Network Authentication Required
        if (code in 300..399) {
            if (location.isNullOrBlank()) return Result.Unknown
            return Result.Portal(URL(URL(url), location).toString())
        }
        // a different page instead of the check page = the portal served it
        return if (code in 200..299 && body.isNotBlank()) Result.Portal(url) else Result.Unknown
    }

    /**
     * Surely logged in: no check page meets a portal and at least two come through
     * (one alone may be let through before the login). Blocking.
     */
    fun surelyOpen(network: Network?): Boolean {
        val r = CHECKS.map { fetch(network, it.url) }
        return r.none { it is Result.Portal } && r.count { it == Result.Open } >= 2
    }

    /** Any portal answer wins (some portals let one check through); blocking, call off the main thread. */
    fun run(network: Network?): Result {
        var open = false
        lastError = null
        for (c in CHECKS) {
            when (val r = fetch(network, c.url)) {
                is Result.Portal -> return r
                Result.Open -> open = true
                Result.Unknown -> {}
            }
        }
        return if (open) Result.Open else Result.Unknown
    }

    private fun fetch(network: Network?, url: String): Result = try {
        val u = URL(url)
        val conn = (network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) mqvpn-portal-check")
            val code = conn.responseCode
            val body = try {
                (if (code >= 400) conn.errorStream else conn.inputStream)
                    ?.bufferedReader()?.use { r -> CharArray(4096).let { b -> String(b, 0, maxOf(0, r.read(b))) } }
                    .orEmpty()
            } catch (_: Exception) {
                ""
            }
            classify(url, code, conn.getHeaderField("Location"), body)
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        lastError = e.toString().take(160)
        Result.Unknown
    }

    /** Why the last check page failed (for PortalLog). */
    @Volatile
    var lastError: String? = null
}
