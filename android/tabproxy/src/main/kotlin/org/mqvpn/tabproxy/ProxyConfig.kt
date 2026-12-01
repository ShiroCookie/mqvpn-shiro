// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabproxy

import android.content.Context
import java.net.URLEncoder

/** What the user set in the app; empty host = use the Wi-Fi gateway (the phone). */
data class ProxyConfig(
    val host: String = "",
    val port: Int = 1080,
    val user: String = "",
    val pass: String = "",
    val dns: String = "1.1.1.1",
) {
    /** Problems that block starting, in German for the UI; empty = fine. */
    fun problems(): List<String> = buildList {
        if (port !in 1..65535) add("Port muss zwischen 1 und 65535 liegen")
        if (user.isEmpty() != pass.isEmpty()) add("Benutzer und Passwort beide setzen oder beide leer lassen")
        if (!isIpv4(dns)) add("DNS muss eine IPv4-Adresse sein, z. B. 1.1.1.1")
        if (host.isNotEmpty() && !isIpv4(host)) add("Proxy-Adresse muss eine IPv4-Adresse sein (oder leer)")
    }

    /** socks5://[user:pass@]host:port */
    fun proxyUrl(resolvedHost: String): String {
        val auth = if (user.isNotEmpty()) "${enc(user)}:${enc(pass)}@" else ""
        return "socks5://$auth$resolvedHost:$port"
    }

    /** tun2proxy command line for an already-established TUN. */
    fun cliArgs(tunFd: Int, resolvedHost: String): String = listOf(
        "tun2proxy",
        "--tun-fd", tunFd.toString(),
        "--close-fd-on-drop", "true",
        "--proxy", proxyUrl(resolvedHost),
        "--dns", "over-tcp",
        "--dns-addr", dns,
        "--verbosity", "info",
    ).joinToString(" ") { quote(it) }

    fun save(ctx: Context) {
        prefs(ctx).edit()
            .putString("host", host).putInt("port", port)
            .putString("user", user).putString("pass", pass)
            .putString("dns", dns).apply()
    }

    companion object {
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("tabproxy", Context.MODE_PRIVATE)

        fun load(ctx: Context): ProxyConfig {
            val p = prefs(ctx)
            return ProxyConfig(
                host = p.getString("host", "") ?: "",
                port = p.getInt("port", 1080),
                user = p.getString("user", "") ?: "",
                pass = p.getString("pass", "") ?: "",
                dns = p.getString("dns", "1.1.1.1") ?: "1.1.1.1",
            )
        }

        fun isIpv4(s: String): Boolean {
            val parts = s.split('.')
            return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() <= 255 }
        }

        /** URL userinfo encoding (space as %20, not '+'). */
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        /** Shell-style quoting for tun2proxy's shlex split. */
        internal fun quote(s: String): String =
            if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./:@%=+," }) s
            else "'" + s.replace("'", "'\\''") + "'"
    }
}
