// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.mqvpn.app.backup.BackupData
import com.mqvpn.app.backup.BackupException
import com.mqvpn.app.backup.BackupFile
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.SettingsRepository
import com.mqvpn.app.history.EndReason
import com.mqvpn.app.history.PathTotal
import com.mqvpn.app.history.SessionHistoryStore
import com.mqvpn.app.history.SessionRecord
import com.mqvpn.app.service.PortalStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BackupFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val step = PortalStep("portal.example", "input", "checkbox", "agb", "", "AGB \"ok\" – ä", "", true)
    private val session = SessionRecord(1_000, 9_000, EndReason.ERROR, "x\ty", "vpn.example:443", "Low latency", 8_000, 5, 6, listOf(PathTotal("wifi-1", 5, 6, 7)))
    private val data = BackupData(
        createdMs = 1_766_400_000_000, appVersion = "1.0.0",
        settings = mapOf("server_address" to "vpn.example", "server_port" to 8443, "auth_key" to "k|;\"ü", "kill_switch" to true, "backup_paths" to setOf("WIFI", "CELLULAR")),
        wifiAutoAccept = false, wifiHosts = setOf("a.example", "b.example"),
        portals = mapOf("portal.example" to listOf(step)), sessions = listOf(session),
    )

    @Test
    fun roundTrip() {
        val file = BackupFile.seal(data, "correct horse ü", rounds = 1_000)
        assertTrue(BackupFile.isBackup(file))
        assertEquals(data, BackupFile.open(file, "correct horse ü"))
    }

    @Test
    fun nothingReadableInTheFile() {
        val text = String(BackupFile.seal(data, "password1", rounds = 1_000), Charsets.ISO_8859_1)
        assertFalse("vpn.example" in text || "auth_key" in text)
    }

    @Test
    fun wrongPasswordDamageAndForeignFilesAreRefused() {
        val file = BackupFile.seal(data, "password1", rounds = 1_000)
        assertThrows(BackupException::class.java) { BackupFile.open(file, "password2") }
        for (i in listOf(9, 14, 30, file.size - 1)) { // rounds, salt, iv, ciphertext
            val bad = file.copyOf().also { it[i] = (it[i] + 1).toByte() }
            assertThrows(BackupException::class.java) { BackupFile.open(bad, "password1") }
        }
        assertThrows(BackupException::class.java) { BackupFile.open("PK\u0003\u0004 something else entirely, long enough".toByteArray(), "password1") }
        assertThrows(BackupException::class.java) { BackupFile.open(ByteArray(3), "password1") }
        for (n in listOf(41, 56, 57, file.size - 1)) { // cut off
            assertThrows(BackupException::class.java) { BackupFile.open(file.copyOf(n), "password1") }
        }
    }

    /** Every setting survives: phone A's store → file → phone B's settings. Fails if a new field is not stored. */
    @Test
    fun everySettingReachesTheOtherPhone() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        fun repo(name: String) = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "$name.preferences_pb") })
        val a = repo("a")
        val mine = nonDefault()
        a.save(mine)
        val file = BackupFile.seal(data.copy(settings = a.exportEntries()), "password1", rounds = 1_000)
        assertEquals(mine, repo("b").fromEntries(BackupFile.open(file, "password1").settings))
        scope.cancel()
    }

    @Test
    fun unknownAndMissingKeysAreFine() {
        val r = SettingsRepository(PreferenceDataStoreFactory.create { File(tmp.root, "c.preferences_pb") })
        assertEquals(DemoSettings(serverAddress = "h"), r.fromEntries(mapOf("server_address" to "h", "from_the_future" to 7)))
        assertThrows(ClassCastException::class.java) { r.fromEntries(mapOf("server_port" to "443")) }
    }

    @Test
    fun sessionsMergeWithoutDoubles() {
        val store = SessionHistoryStore(tmp.newFolder())
        store.add(session.copy(startMs = 5_000))
        store.merge(listOf(session, session.copy(startMs = 5_000), session.copy(startMs = 7_000)))
        assertEquals(listOf(1_000L, 5_000L, 7_000L), store.load().map { it.startMs })
    }

    /** DemoSettings with every constructor value different from its default (by reflection, so new fields count too). */
    private fun nonDefault(): DemoSettings {
        val d = DemoSettings()
        val ctor = DemoSettings::class.java.constructors.filter { c -> c.parameterTypes.none { it.name.contains("DefaultConstructorMarker") } }.maxBy { it.parameterCount }
        val values = (1..ctor.parameterCount).map { DemoSettings::class.java.getMethod("component$it").invoke(d) }
        val changed = values.map { v ->
            when (v) {
                is Boolean -> !v
                is Int -> v + 1
                is String -> v + "x"
                is Set<*> -> setOf("WIFI", "ETHERNET")
                else -> error("unexpected type ${v?.javaClass}")
            }
        }
        return ctor.newInstance(*changed.toTypedArray()) as DemoSettings
    }
}
