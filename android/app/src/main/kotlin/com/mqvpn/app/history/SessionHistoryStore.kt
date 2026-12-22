// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.history

import java.io.File

/**
 * Finished sessions in `<dir>/session_history.tsv` (oldest first, at most
 * [maxRecords]) plus a checkpoint of the running session in
 * `session_ongoing.tsv`, so a session survives the process being killed.
 * Every write is temp-file + rename, so a crash never leaves half a file.
 * Plain java.io — no Android types; not thread-safe (the recorder is the only caller).
 */
class SessionHistoryStore(private val dir: File, private val maxRecords: Int = 200) {
    private val historyFile get() = File(dir, "session_history.tsv")
    private val ongoingFile get() = File(dir, "session_ongoing.tsv")

    /** Oldest first. Damaged lines are skipped. */
    fun load(): List<SessionRecord> = readRecords(historyFile)

    /** Appends [r], drops the oldest beyond [maxRecords]; returns the new list (oldest first). */
    fun add(r: SessionRecord): List<SessionRecord> {
        val all = (load() + r).takeLast(maxRecords)
        writeAtomic(historyFile, all.joinToString("\n") { SessionHistoryCodec.encode(it) } + "\n")
        return all
    }

    /** Adds sessions from a backup that are not here yet; returns the new list (oldest first). */
    fun merge(more: List<SessionRecord>): List<SessionRecord> {
        val all = (load() + more).distinctBy { it.startMs }.sortedBy { it.startMs }.takeLast(maxRecords)
        if (all.isNotEmpty()) writeAtomic(historyFile, all.joinToString("\n") { SessionHistoryCodec.encode(it) } + "\n")
        return all
    }

    fun clear() {
        historyFile.delete()
        ongoingFile.delete()
    }

    /** Checkpoint of the session in progress (overwritten each time). */
    fun saveOngoing(r: SessionRecord) = writeAtomic(ongoingFile, SessionHistoryCodec.encode(r) + "\n")

    fun clearOngoing() {
        ongoingFile.delete()
    }

    /**
     * A checkpoint left by a process that died mid-session becomes a finished
     * [EndReason.INTERRUPTED] record. Call once at startup, before recording.
     */
    fun recoverOngoing(): List<SessionRecord> {
        val r = readRecords(ongoingFile).lastOrNull()
        ongoingFile.delete()
        return if (r != null) add(r.copy(endReason = EndReason.INTERRUPTED)) else load()
    }

    private fun readRecords(f: File): List<SessionRecord> =
        if (!f.exists()) emptyList()
        else try {
            f.readLines().mapNotNull { SessionHistoryCodec.decode(it) }
        } catch (e: java.io.IOException) {
            emptyList()
        }

    private fun writeAtomic(target: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }
}
