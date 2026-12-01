// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabproxy

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One screen: status, a big on/off button, the few settings, the log. */
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var dot: View
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var rates: TextView
    private lateinit var toggle: Button
    private lateinit var host: EditText
    private lateinit var port: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var dns: EditText
    private lateinit var logView: TextView
    private lateinit var logToggle: TextView
    private var showLog = false
    private var last: Triple<Long, Long, Long>? = null // time, tx, rx

    private val dark get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val fg get() = if (dark) Color.rgb(0xF4, 0xF4, 0xF5) else Color.rgb(0x18, 0x18, 0x1B)
    private val muted get() = if (dark) Color.rgb(0xA1, 0xA1, 0xAA) else Color.rgb(0x71, 0x71, 0x7A)
    private val card get() = if (dark) Color.rgb(0x1F, 0x1F, 0x23) else Color.WHITE
    private val page get() = if (dark) Color.rgb(0x0F, 0x0F, 0x11) else Color.rgb(0xF4, 0xF4, 0xF5)
    private val indigo = Color.rgb(0x63, 0x66, 0xF1)

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = page
        val cfg = ProxyConfig.load(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        // header
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(View(this@MainActivity).apply {
                background = getDrawable(R.drawable.ic_launcher)
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                addView(text("mqvpn Proxy", 22f, fg, bold = true))
                addView(text("Das ganze Tablet über das Handy – gebündelt", 14f, muted))
            })
        })

        // status card
        val status = cardLayout()
        status.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            dot = View(this@MainActivity)
            addView(dot, LinearLayout.LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(10) })
            title = text("", 24f, fg, bold = true)
            addView(title)
        })
        detail = text("", 15f, muted).apply { setPadding(0, dp(6), 0, 0) }
        status.addView(detail)
        rates = text("", 20f, fg).apply { setPadding(0, dp(10), 0, 0); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        status.addView(rates)
        toggle = Button(this).apply {
            textSize = 18f
            isAllCaps = false
            setTextColor(Color.WHITE)
            stateListAnimator = null
            setOnClickListener { onToggle() }
        }
        status.addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(16) })
        root.addView(status)

        // settings card
        val set = cardLayout()
        set.addView(text("Einstellungen", 18f, fg, bold = true))
        set.addView(text("Wie im mqvpn-Handy unter SOCKS5-Proxy eingetragen", 13f, muted))
        host = field(set, "Proxy-Adresse", cfg.host, "automatisch (WLAN-Gateway)", InputType.TYPE_CLASS_TEXT)
        port = field(set, "Port", cfg.port.toString(), "1080", InputType.TYPE_CLASS_NUMBER)
        user = field(set, "Benutzer", cfg.user, "wie in der mqvpn-App", InputType.TYPE_CLASS_TEXT)
        pass = field(set, "Passwort", cfg.pass, "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        dns = field(set, "DNS-Server (über das Handy)", cfg.dns, "1.1.1.1", InputType.TYPE_CLASS_TEXT)
        root.addView(set)

        // log card
        val log = cardLayout()
        logToggle = text("Protokoll anzeigen", 15f, indigo, bold = true).apply {
            setOnClickListener { showLog = !showLog; refresh() }
        }
        log.addView(logToggle)
        logView = text("", 12f, muted).apply { typeface = Typeface.MONOSPACE; visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
        log.addView(logView)
        root.addView(log)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(page)
            isFillViewport = true
            addView(root)
        })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun cardLayout() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(card, 20)
        elevation = dp(1).toFloat()
        setPadding(dp(20), dp(20), dp(20), dp(20))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
    }

    private fun field(parent: LinearLayout, label: String, value: String, hint: String, type: Int): EditText {
        parent.addView(text(label, 14f, fg).apply { setPadding(0, dp(14), 0, dp(4)) })
        val e = EditText(this).apply {
            setText(value)
            this.hint = hint
            inputType = type
            isSingleLine = true
            setTextColor(fg)
            setHintTextColor(muted)
            background = round(if (dark) Color.rgb(0x2A, 0x2A, 0x2F) else Color.rgb(0xF4, 0xF4, 0xF5), 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        parent.addView(e, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return e
    }

    private fun currentConfig() = ProxyConfig(
        host = host.text.toString().trim(),
        port = port.text.toString().trim().toIntOrNull() ?: -1,
        user = user.text.toString(),
        pass = pass.text.toString(),
        dns = dns.text.toString().trim().ifEmpty { "1.1.1.1" },
    )

    private fun onToggle() {
        val phase = ProxyService.status.phase
        if (phase == ProxyService.Phase.ON || phase == ProxyService.Phase.STARTING) {
            ProxyService.stop(this)
            return
        }
        val cfg = currentConfig()
        val p = cfg.problems()
        if (p.isNotEmpty()) {
            detail.text = p.joinToString("\n")
            detail.setTextColor(Color.rgb(0xEF, 0x44, 0x44))
            return
        }
        cfg.save(this)
        val ask = VpnService.prepare(this)
        if (ask != null) startActivityForResult(ask, 1) else ProxyService.start(this)
    }

    @Deprecated("platform Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) ProxyService.start(this)
    }

    override fun onResume() {
        super.onResume()
        tick()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacksAndMessages(null)
    }

    private fun tick() {
        refresh()
        ui.postDelayed(::tick, 1000)
    }

    private fun rate(bytesPerSec: Double): String {
        val bits = bytesPerSec * 8
        return when {
            bits >= 1e6 -> "%.1f Mbit/s".format(bits / 1e6)
            else -> "%.0f kbit/s".format(bits / 1e3)
        }
    }

    private fun amount(b: Long): String = when {
        b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
        else -> "%d kB".format(b / 1024)
    }

    private fun refresh() {
        val s = ProxyService.status
        val (word, color) = when (s.phase) {
            ProxyService.Phase.ON -> "Verbunden" to Color.rgb(0x22, 0xC5, 0x5E)
            ProxyService.Phase.STARTING -> "Verbinde …" to Color.rgb(0xF5, 0x9E, 0x0B)
            ProxyService.Phase.FAILED -> "Nicht verbunden" to Color.rgb(0xEF, 0x44, 0x44)
            ProxyService.Phase.OFF -> "Aus" to muted
        }
        title.text = word
        dot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        detail.setTextColor(if (s.phase == ProxyService.Phase.FAILED) Color.rgb(0xEF, 0x44, 0x44) else muted)
        detail.text = when (s.phase) {
            ProxyService.Phase.OFF -> {
                val gw = ProxyService.wifiGateway(this)?.first
                if (gw != null) "Handy gefunden: $gw – zum Einschalten tippen" else "Mit dem Hotspot des Handys verbinden"
            }
            ProxyService.Phase.ON -> "Über ${s.target} · seit ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(s.sinceMs)}"
            else -> s.message
        }
        val running = s.phase == ProxyService.Phase.ON || s.phase == ProxyService.Phase.STARTING
        toggle.text = if (running) "Ausschalten" else "Einschalten"
        toggle.background = round(if (running) Color.rgb(0xEF, 0x44, 0x44) else indigo, 16)

        if (s.phase == ProxyService.Phase.ON) {
            val t = Native.traffic()
            val now = System.nanoTime()
            val prev = last
            last = Triple(now, t[0], t[1])
            if (prev != null) {
                val dt = (now - prev.first) / 1e9
                rates.text = "↓ ${rate((t[1] - prev.third) / dt)}   ↑ ${rate((t[0] - prev.second) / dt)}\n" +
                    "zusammen ↓ ${amount(t[1])} · ↑ ${amount(t[0])}"
                rates.textSize = 18f
            }
            rates.visibility = View.VISIBLE
        } else {
            last = null
            rates.visibility = View.GONE
        }
        logToggle.text = if (showLog) "Protokoll ausblenden" else "Protokoll anzeigen"
        logView.visibility = if (showLog) View.VISIBLE else View.GONE
        if (showLog) logView.text = Native.log().ifEmpty { "(noch nichts)" }
    }
}
