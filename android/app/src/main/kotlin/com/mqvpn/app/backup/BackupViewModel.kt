// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.backup

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.SettingsRepository
import com.mqvpn.app.history.SessionRecorder
import com.mqvpn.app.service.PortalRecipes
import com.mqvpn.app.service.WifiLoginPrefs
import com.mqvpn.app.ui.SettingsViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** A decrypted backup, shown before anything is changed. */
class BackupPreview(val data: BackupData, val settings: DemoSettings)

data class BackupUi(
    val busy: Boolean = false,
    /** Encrypted and waiting for the user to choose where to save it. */
    val readyToSave: Boolean = false,
    /** A backup file was chosen and wants its password. */
    val needsPassword: Boolean = false,
    val preview: BackupPreview? = null,
    val message: String? = null,
    val error: String? = null,
    val restored: Boolean = false,
)

@HiltViewModel
class BackupViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: SettingsRepository,
    private val recorder: SessionRecorder,
) : ViewModel() {
    private val _ui = MutableStateFlow(BackupUi())
    val ui: StateFlow<BackupUi> = _ui.asStateFlow()

    private var sealed: ByteArray? = null
    private var chosen: ByteArray? = null

    private fun run(what: String, block: suspend () -> BackupUi) {
        if (_ui.value.busy) return
        val before = _ui.value.copy(message = null, error = null)
        _ui.value = before.copy(busy = true)
        viewModelScope.launch {
            _ui.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupException) {
                before.copy(error = e.message)
            } catch (e: Exception) {
                before.copy(error = "$what failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun prepare(password: String, settingsVm: SettingsViewModel) = run("Backup") {
        settingsVm.flush() // an edit made a moment ago belongs in it
        sealed = withContext(Dispatchers.Default) {
            BackupFile.seal(
                BackupData(
                    createdMs = System.currentTimeMillis(),
                    appVersion = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty(),
                    settings = repository.exportEntries(),
                    wifiAutoAccept = WifiLoginPrefs.autoAccept(ctx),
                    wifiHosts = WifiLoginPrefs.hosts(ctx),
                    portals = PortalRecipes.all(ctx),
                    sessions = recorder.history.value.reversed(),
                ),
                password,
            )
        }
        BackupUi(readyToSave = true)
    }

    /** The save dialog is on its way: show it once only. */
    fun saveDialogShown() {
        _ui.value = _ui.value.copy(readyToSave = false)
    }

    fun save(uri: Uri?) {
        val bytes = sealed ?: return
        sealed = null
        if (uri == null) return // dialog cancelled
        run("Saving") {
            withContext(Dispatchers.IO) {
                (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw BackupException("The file can't be written"))
                    .use { it.write(bytes) }
            }
            BackupUi(message = "Backup saved. Keep the password: without it nobody can open the file, you included.")
        }
    }

    fun choose(uri: Uri?) {
        if (uri == null) return
        run("Reading") {
            val bytes = withContext(Dispatchers.IO) {
                (ctx.contentResolver.openInputStream(uri) ?: throw BackupException("The file can't be read")).use { s ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > BackupFile.MAX_BYTES) throw BackupException("This is not an mqvpn backup")
                    }
                    out.toByteArray()
                }
            }
            if (!BackupFile.isBackup(bytes)) throw BackupException("This is not an mqvpn backup")
            chosen = bytes
            BackupUi(needsPassword = true)
        }
    }

    fun unlock(password: String) {
        val bytes = chosen ?: return
        run("Opening") {
            withContext(Dispatchers.Default) {
                val d = BackupFile.open(bytes, password)
                val s = try {
                    repository.fromEntries(d.settings)
                } catch (_: ClassCastException) {
                    throw BackupException("The backup can't be read")
                }
                BackupUi(preview = BackupPreview(d, s))
            }
        }
    }

    fun restore(settingsVm: SettingsViewModel) {
        val p = _ui.value.preview ?: return
        run("Restore") {
            if (!p.settings.isValid()) throw BackupException("The settings in this backup are not complete")
            if (!settingsVm.replaceAll(p.settings)) {
                throw BackupException("The settings could not be saved. While mqvpn is connecting they are locked – try again.")
            }
            withContext(Dispatchers.IO) {
                WifiLoginPrefs.setAutoAccept(ctx, p.data.wifiAutoAccept)
                WifiLoginPrefs.setHosts(ctx, p.data.wifiHosts)
                PortalRecipes.merge(ctx, p.data.portals)
            }
            recorder.merge(p.data.sessions)
            chosen = null
            BackupUi(message = "Restored. This phone is now set up like in the backup.", restored = true)
        }
    }

    /** Forget a chosen file or preview. */
    fun cancel() {
        if (_ui.value.busy) return
        chosen = null
        _ui.value = BackupUi()
    }
}
