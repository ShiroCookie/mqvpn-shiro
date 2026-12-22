// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.backup

import com.mqvpn.app.history.SessionHistoryCodec
import com.mqvpn.app.history.SessionRecord
import com.mqvpn.app.service.PortalStep
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** What a backup holds: everything needed to set up another phone like this one. */
data class BackupData(
    val createdMs: Long,
    val appVersion: String,
    /** All stored settings by key (SettingsRepository.exportEntries): server, keys, WireGuard devices, proxy … */
    val settings: Map<String, Any>,
    val wifiAutoAccept: Boolean,
    val wifiHosts: Set<String>,
    val portals: Map<String, List<PortalStep>>,
    val sessions: List<SessionRecord>,
)

class BackupException(message: String) : Exception(message)

/**
 * The backup file: a small header and the JSON of [BackupData], encrypted with a key
 * from the user's password (it holds the server key and the WireGuard private keys).
 *
 * magic(8) | PBKDF2 rounds(4) | salt(16) | iv(12) | AES-256-GCM ciphertext + tag;
 * the header is authenticated too. Pure Kotlin, no Android types.
 */
object BackupFile {
    const val MIN_PASSWORD = 8
    const val MAX_BYTES = 8 * 1024 * 1024
    private val MAGIC = "MQSHBK01".toByteArray(Charsets.US_ASCII)
    private const val ROUNDS = 600_000
    private const val MAX_ROUNDS = 5_000_000
    private const val HEADER = 8 + 4 + 16 + 12
    private const val TAG = 16
    private const val FORMAT = 1

    fun seal(d: BackupData, password: String, rounds: Int = ROUNDS): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).putInt(rounds).put(salt).put(iv).array()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(password, salt, rounds), GCMParameterSpec(128, iv))
        c.updateAAD(header)
        return header + c.doFinal(toJson(d).toByteArray(Charsets.UTF_8))
    }

    fun isBackup(file: ByteArray): Boolean = file.size > HEADER && file.copyOf(MAGIC.size).contentEquals(MAGIC)

    /** Throws [BackupException] with a text for the user. */
    fun open(file: ByteArray, password: String): BackupData {
        if (!isBackup(file)) throw BackupException("This is not an mqvpn backup")
        val b = ByteBuffer.wrap(file, MAGIC.size, HEADER - MAGIC.size)
        val rounds = b.int
        val salt = ByteArray(16).also { b.get(it) }
        val iv = ByteArray(12).also { b.get(it) }
        if (rounds !in 1..MAX_ROUNDS || file.size < HEADER + TAG) throw BackupException("The backup is damaged")
        val plain = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(password, salt, rounds), GCMParameterSpec(128, iv))
            c.updateAAD(file, 0, HEADER)
            c.doFinal(file, HEADER, file.size - HEADER)
        } catch (_: Exception) {
            // mostly AEADBadTagException; some crypto providers throw unchecked ones for damaged data
            throw BackupException("Wrong password, or the file is damaged")
        }
        return try {
            fromJson(String(plain, Charsets.UTF_8))
        } catch (e: BackupException) {
            throw e
        } catch (_: Exception) {
            throw BackupException("The backup can't be read")
        }
    }

    private fun key(password: String, salt: ByteArray, rounds: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, rounds, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }

    private fun toJson(d: BackupData): String {
        val settings = JSONObject()
        for ((k, v) in d.settings) settings.put(k, if (v is Set<*>) JSONArray(v.map { it.toString() }.sorted()) else v)
        val portals = JSONObject()
        for ((site, steps) in d.portals) portals.put(site, JSONArray(steps.map { it.toJson() }))
        return JSONObject()
            .put("format", FORMAT)
            .put("created", d.createdMs)
            .put("app", d.appVersion)
            .put("settings", settings)
            .put("wifiAutoAccept", d.wifiAutoAccept)
            .put("wifiHosts", JSONArray(d.wifiHosts.sorted()))
            .put("portals", portals)
            .put("sessions", JSONArray(d.sessions.map { SessionHistoryCodec.encode(it) }))
            .toString()
    }

    private fun fromJson(text: String): BackupData {
        val o = JSONObject(text)
        if (o.getInt("format") > FORMAT) throw BackupException("This backup is from a newer app version – update the app first")
        val s = o.getJSONObject("settings")
        val p = o.getJSONObject("portals")
        return BackupData(
            createdMs = o.getLong("created"),
            appVersion = o.getString("app"),
            settings = s.keys().asSequence().associateWith { k ->
                val v = s.get(k)
                if (v is JSONArray) strings(v).toSet() else v
            },
            wifiAutoAccept = o.getBoolean("wifiAutoAccept"),
            wifiHosts = strings(o.getJSONArray("wifiHosts")).toSet(),
            portals = p.keys().asSequence().associateWith { site ->
                val a = p.getJSONArray(site)
                (0 until a.length()).map { PortalStep.fromJson(site, a.getJSONObject(it)) }
            },
            sessions = strings(o.getJSONArray("sessions")).mapNotNull { SessionHistoryCodec.decode(it) },
        )
    }

    private fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }
}
