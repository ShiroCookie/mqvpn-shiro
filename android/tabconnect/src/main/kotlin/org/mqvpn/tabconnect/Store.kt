// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabconnect

import android.content.Context

/** App-private settings (excluded from backup, see data_extraction_rules.xml). */
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("connect", Context.MODE_PRIVATE)

    /** The config as scanned/pasted; contains the private key. */
    var config: String?
        get() = prefs.getString("config", null)
        set(v) = prefs.edit().putString("config", v).apply()

    var auto: Boolean
        get() = prefs.getBoolean("auto", false)
        set(v) = prefs.edit().putBoolean("auto", v).apply()
}
