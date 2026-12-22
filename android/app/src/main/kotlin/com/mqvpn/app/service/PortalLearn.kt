// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.service

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the Wi-Fi login handling saw and did – shown in the app (settings ▸ Wi-Fi login
 * log) so a portal that fails can be looked at. A plain file, because the main process
 * and the ":portal" process both write. No page contents, nothing typed.
 */
object PortalLog {
    private const val FILE = "portal_log.txt"
    private const val KEEP = 300
    private val fmt = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMANY)

    @Synchronized
    fun add(ctx: Context, msg: String) {
        try {
            val f = File(ctx.filesDir, FILE)
            f.appendText("${fmt.format(Date())}  $msg\n")
            if (f.length() > 64 * 1024) {
                val lines = f.readLines()
                f.writeText(lines.takeLast(KEEP).joinToString("\n", postfix = "\n"))
            }
        } catch (_: Exception) {
        }
    }

    fun read(ctx: Context): String = try {
        File(ctx.filesDir, FILE).takeIf { it.exists() }?.readText().orEmpty()
    } catch (_: Exception) {
        ""
    }

    fun clear(ctx: Context) {
        File(ctx.filesDir, FILE).delete()
    }
}

/** One learned click: which element, matched by id, name, text or link. */
data class PortalStep(
    val host: String,
    val tag: String,
    val type: String,
    val id: String,
    val name: String,
    val text: String,
    val href: String,
    /** For checkboxes/radios: the state wanted; null = press it. */
    val checked: Boolean?,
) {
    val isBox: Boolean get() = checked != null

    fun toJson(): JSONObject = JSONObject()
        .put("host", host).put("tag", tag).put("type", type).put("id", id).put("name", name)
        .put("text", text).put("href", href).put("checked", checked ?: JSONObject.NULL)

    fun describe(): String = when {
        isBox -> "tick \"${text.ifBlank { name.ifBlank { id } }}\""
        else -> "press \"${text.ifBlank { name.ifBlank { id.ifBlank { href } } }}\""
    }

    companion object {
        fun fromJson(host: String, o: JSONObject) = PortalStep(
            host = o.optString("host", host).lowercase(),
            tag = o.optString("tag"),
            type = o.optString("type"),
            id = o.optString("id"),
            name = o.optString("name"),
            text = o.optString("text"),
            href = o.optString("href"),
            checked = if (o.isNull("checked")) null else o.optBoolean("checked"),
        )
    }
}

/**
 * Clicks learned on a login page (PortalActivity), replayed by PortalService.
 * Keyed by the portal's site (WifiLoginPrefs.approvable of the first page host).
 * A file, read fresh each time, because both processes use it.
 */
object PortalRecipes {
    private const val FILE = "portal_recipes.json"

    @Synchronized
    fun all(ctx: Context): Map<String, List<PortalStep>> = try {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) {
            emptyMap()
        } else {
            val o = JSONObject(f.readText())
            o.keys().asSequence().associateWith { site ->
                val a = o.getJSONArray(site)
                (0 until a.length()).map { PortalStep.fromJson(site, a.getJSONObject(it)) }
            }
        }
    } catch (_: Exception) {
        emptyMap()
    }

    @Synchronized
    private fun write(ctx: Context, map: Map<String, List<PortalStep>>) {
        val o = JSONObject()
        for ((site, steps) in map) o.put(site, JSONArray(steps.map { it.toJson() }))
        File(ctx.filesDir, FILE).writeText(o.toString())
    }

    fun save(ctx: Context, site: String, steps: List<PortalStep>) = write(ctx, all(ctx) + (site to steps))

    /** From a backup: its recipes win over the ones here. */
    fun merge(ctx: Context, more: Map<String, List<PortalStep>>) = write(ctx, all(ctx) + more)

    fun remove(ctx: Context, site: String) = write(ctx, all(ctx) - site)

    /** The recipe for a page on [host], if any (same site or a sub-host of it). */
    fun find(ctx: Context, host: String): Pair<String, List<PortalStep>>? {
        val all = all(ctx)
        val site = all.keys.firstOrNull { WifiLoginPrefs.matches(listOf(it), host) } ?: return null
        return site to all.getValue(site)
    }

    /** Clicks worth keeping: one entry per box (its last state, at its first place), no repeats. */
    fun tidy(steps: List<PortalStep>): List<PortalStep> {
        val out = mutableListOf<PortalStep>()
        for (s in steps) {
            val same = if (s.isBox) out.indexOfFirst { it.copy(checked = null) == s.copy(checked = null) } else -1
            when {
                same >= 0 -> out[same] = s
                out.lastOrNull() == s -> {}
                else -> out += s
            }
        }
        return out
    }
}
