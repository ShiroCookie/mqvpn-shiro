// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

/**
 * One [SessionRecord] per line: `v1` then tab-separated `key=value` fields.
 * Unknown keys are ignored and missing ones take the record's defaults, so
 * fields can be added later without a migration. Values escape `\`, tab and
 * newline. Paths: `iface:rx:tx:activeMs` joined by `,` (interface names
 * contain none of `:` `,` tab); the older `iface:rx:tx` still decodes.
 */
object SessionHistoryCodec {
    private const val VERSION = "v1"

    fun encode(r: SessionRecord): String = buildList {
        add(VERSION)
        add("start=${r.startMs}")
        add("end=${r.endMs}")
        add("reason=${r.endReason.name}")
        r.errorText?.let { add("error=${esc(it)}") }
        add("server=${esc(r.server)}")
        add("mode=${esc(r.mode)}")
        add("connected=${r.connectedMs}")
        add("rx=${r.bytesRx}")
        add("tx=${r.bytesTx}")
        add("paths=" + r.paths.joinToString(",") { "${esc(it.iface)}:${it.bytesRx}:${it.bytesTx}:${it.activeMs}" })
        add("peakDl=${r.peakDlBps}")
        add("peakUl=${r.peakUlBps}")
        r.avgSrttMs?.let { add("srttAvg=$it") }
        r.minSrttMs?.let { add("srttMin=$it") }
        r.lossFraction?.let { add("loss=$it") }
        add("reconnects=${r.reconnects}")
    }.joinToString("\t")

    /** null for a blank, foreign or damaged line — the store skips it. */
    fun decode(line: String): SessionRecord? {
        val parts = line.split('\t')
        if (parts.firstOrNull() != VERSION) return null
        val f = parts.drop(1).mapNotNull { p ->
            val i = p.indexOf('=')
            if (i <= 0) null else p.substring(0, i) to unesc(p.substring(i + 1))
        }.toMap()
        return try {
            SessionRecord(
                startMs = f.getValue("start").toLong(),
                endMs = f.getValue("end").toLong(),
                endReason = EndReason.valueOf(f.getValue("reason")),
                errorText = f["error"],
                server = f["server"].orEmpty(),
                mode = f["mode"].orEmpty(),
                connectedMs = f["connected"]?.toLong() ?: 0,
                bytesRx = f["rx"]?.toLong() ?: 0,
                bytesTx = f["tx"]?.toLong() ?: 0,
                paths = f["paths"].orEmpty().split(',').filter { it.isNotEmpty() }.map {
                    val f4 = it.split(':')
                    require(f4.size == 3 || f4.size == 4)
                    PathTotal(f4[0], f4[1].toLong(), f4[2].toLong(), f4.getOrNull(3)?.toLong() ?: 0L)
                },
                peakDlBps = f["peakDl"]?.toLong() ?: 0,
                peakUlBps = f["peakUl"]?.toLong() ?: 0,
                avgSrttMs = f["srttAvg"]?.toInt(),
                minSrttMs = f["srttMin"]?.toInt(),
                lossFraction = f["loss"]?.toDouble(),
                reconnects = f["reconnects"]?.toInt() ?: 0,
            )
        } catch (e: RuntimeException) { // NoSuchElement, NumberFormat, IllegalArgument, IndexOutOfBounds
            null
        }
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")

    private fun unesc(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}
