// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mqvpn.app.backup.BackupFile
import com.mqvpn.app.backup.BackupPreview
import com.mqvpn.app.backup.BackupViewModel
import com.mqvpn.app.data.ServerAddressField
import com.mqvpn.app.ui.SettingsViewModel
import com.mqvpn.app.ui.components.DetailScreen
import com.mqvpn.app.ui.components.Hairline
import com.mqvpn.app.ui.components.SectionLabel
import com.mqvpn.app.ui.theme.LocalMqColors
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One encrypted file with everything, to set up another phone. [onRestored] = leave (from Setup: to the app). */
@Composable
fun BackupScreen(
    settingsVm: SettingsViewModel,
    onBack: () -> Unit,
    onRestored: () -> Unit,
    /** From Setup on a new phone there is nothing to save yet. */
    restoreOnly: Boolean = false,
    vm: BackupViewModel = hiltViewModel(),
) {
    val c = LocalMqColors.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { vm.save(it) }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { vm.choose(it) }
    var pw by remember { mutableStateOf("") }
    var pw2 by remember { mutableStateOf("") }
    var openPw by remember { mutableStateOf("") }

    LaunchedEffect(ui.readyToSave) {
        if (ui.readyToSave) {
            vm.saveDialogShown()
            pw = ""; pw2 = ""
            saver.launch("mqvpn-backup-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".mqbackup")
        }
    }
    LaunchedEffect(ui.needsPassword) { openPw = "" }

    DetailScreen(if (restoreOnly) "Restore a backup" else "Backup and restore", onBack) {
        if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent)
        ui.message?.let { Text(it, color = c.green, fontSize = 13.sp, lineHeight = 19.sp) }
        ui.error?.let { Text(it, color = c.red, fontSize = 13.sp, lineHeight = 19.sp) }
        if (ui.restored) ActionButton("Done", true, onRestored)

        val preview = ui.preview
        if (preview != null) {
            Preview(preview)
            Text(
                "Restoring replaces the settings on this phone. Learned Wi-Fi logins and past sessions are added to the ones here.",
                color = c.t2, fontSize = 12.sp, lineHeight = 17.sp,
            )
            ActionButton("Restore", !ui.busy) { vm.restore(settingsVm) }
            TextButton(vm::cancel, Modifier.fillMaxWidth(), enabled = !ui.busy) { Text("Cancel", color = c.t2, fontSize = 13.sp) }
            return@DetailScreen
        }

        if (!restoreOnly && !ui.needsPassword) Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Save")
            MqCard(padding = PaddingValues14) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "One file with everything: server and key, all settings, WireGuard devices, proxy login, " +
                            "Wi-Fi logins and past sessions. It is encrypted with your password.",
                        color = c.t2, fontSize = 12.sp, lineHeight = 17.sp,
                    )
                    PasswordField("Password", pw, !ui.busy, pw.isNotEmpty() && pw.length < BackupFile.MIN_PASSWORD, "At least ${BackupFile.MIN_PASSWORD} characters") { pw = it }
                    PasswordField("Repeat password", pw2, !ui.busy, pw2.isNotEmpty() && pw2 != pw, if (pw2.isNotEmpty() && pw2 != pw) "Not the same" else null) { pw2 = it }
                    ActionButton("Save backup…", !ui.busy && pw.length >= BackupFile.MIN_PASSWORD && pw == pw2) { vm.prepare(pw, settingsVm) }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            SectionLabel("Restore")
            MqCard(padding = PaddingValues14) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!ui.needsPassword) {
                        Text("Choose a backup file. You see what is in it before anything changes.", color = c.t2, fontSize = 12.sp, lineHeight = 17.sp)
                        ActionButton("Choose backup…", !ui.busy) { opener.launch(arrayOf("*/*")) }
                    } else {
                        PasswordField("Password of the backup", openPw, !ui.busy, false, null) { openPw = it }
                        ActionButton("Open", !ui.busy && openPw.isNotEmpty()) { vm.unlock(openPw) }
                        TextButton(vm::cancel, Modifier.fillMaxWidth(), enabled = !ui.busy) { Text("Cancel", color = c.t2, fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Preview(p: BackupPreview) {
    val c = LocalMqColors.current
    val s = p.settings
    val rows = listOf(
        "Saved" to DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(p.data.createdMs)),
        "App version" to p.data.appVersion,
        "Server" to if (s.serverAddress.isBlank()) "—" else ServerAddressField.format(s.serverAddress, s.serverPort),
        "Access key" to if (s.authKey.isBlank()) "none" else "included",
        "WireGuard devices" to s.wgDeviceList().let { d -> if (d.isEmpty()) "none" else d.joinToString(", ") { it.name } },
        "Apps past the VPN" to s.excludedAppSet().size.toString(),
        "Wi-Fi logins" to (p.data.wifiHosts + p.data.portals.keys).size.toString(),
        "Past sessions" to p.data.sessions.size.toString(),
    )
    MqCard(padding = PaddingValuesRows) {
        Column {
            rows.forEachIndexed { i, (k, v) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(k, color = c.t2, fontSize = 12.5.sp)
                    Text(v, color = c.text, fontSize = 12.5.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(1f))
                }
                if (i != rows.lastIndex) Hairline()
            }
        }
    }
}

@Composable
private fun PasswordField(label: String, value: String, enabled: Boolean, isError: Boolean, hint: String?, onChange: (String) -> Unit) {
    val c = LocalMqColors.current
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, enabled = enabled, isError = isError, singleLine = true,
        supportingText = hint?.let { { Text(it) } },
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = { TextButton({ shown = !shown }) { Text(if (shown) "Hide" else "Show", color = c.accent, fontSize = 12.sp) } },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ActionButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val c = LocalMqColors.current
    Button(
        onClick, Modifier.fillMaxWidth(), enabled = enabled, shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = androidx.compose.ui.graphics.Color.White),
    ) { Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
}
