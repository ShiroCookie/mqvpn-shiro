// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.screens

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.mqvpn.app.ui.components.ToggleRow
import com.mqvpn.app.ui.components.DetailList
import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mqvpn.app.ui.SettingsViewModel
import com.mqvpn.app.ui.components.DetailScreen
import com.mqvpn.app.ui.theme.LocalMqColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An installed app that uses the network. */
private data class NetApp(val pkg: String, val label: String, val system: Boolean, val icon: ImageBitmap?)

/** Apps that bypass the VPN (MqvpnConfig.excludedApps), e.g. Android Auto. */
@Composable
fun AppsBypassScreen(settingsVm: SettingsViewModel, onBack: () -> Unit) {
    val c = LocalMqColors.current
    val ctx = LocalContext.current
    val s by settingsVm.draft.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    var apps by remember { mutableStateOf<List<NetApp>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
                .filter { it.packageName != ctx.packageName }
                .filter { p -> p.requestedPermissions?.contains(Manifest.permission.INTERNET) == true }
                .mapNotNull { p ->
                    val ai = p.applicationInfo ?: return@mapNotNull null
                    val icon = runCatching { pm.getApplicationIcon(ai).toBitmap(72, 72).asImageBitmap() }.getOrNull()
                    NetApp(
                        p.packageName,
                        pm.getApplicationLabel(ai).toString(),
                        ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 &&
                            pm.getLaunchIntentForPackage(p.packageName) == null,
                        icon,
                    )
                }
                .sortedBy { it.label.lowercase() }
        }
    }

    val d = s ?: return
    val selected = d.excludedAppSet()
    val list = apps
    val q = query.trim().lowercase()
    val shown = remember(list, selected, showSystem, q) {
        list.orEmpty()
            .filter { it.pkg in selected || showSystem || !it.system }
            .filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
            .sortedByDescending { it.pkg in selected } // stable: selected first, then by name
    }
    // apps chosen earlier but no longer installed
    val missing = if (list == null) emptyList() else (selected - list.map { it.pkg }.toSet()).toList()
    DetailList("Apps that bypass the VPN", onBack) {
      item(key = "head") { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            "These apps use Wi-Fi or mobile data directly, without the tunnel and without bonding – " +
                "useful for Android Auto, casting to a TV, or apps that refuse VPNs. Changes reconnect the tunnel.",
            color = c.t2, fontSize = 14.sp, lineHeight = 20.sp,
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search apps") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        ToggleRow("Show system apps", null, showSystem, enabled = true, last = true) { showSystem = it }
        if (list == null) Text("Loading apps…", color = c.t2, fontSize = 14.sp)
        else if (shown.isEmpty()) Text("No app found", color = c.t2, fontSize = 14.sp)
      } }
            items(shown, key = { it.pkg }) { a ->
                val on = a.pkg in selected
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(on, enabled = editable, role = Role.Checkbox) { v -> settingsVm.update { it.withExcludedApp(a.pkg, v) } }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (a.icon != null) Image(a.icon, null, Modifier.size(32.dp)) else Spacer(Modifier.size(32.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.label, color = c.text, fontSize = 15.sp)
                        Text(a.pkg, color = c.t2, fontSize = 12.sp)
                    }
                    Checkbox(on, null, enabled = editable)
                }
            }
            items(missing, key = { it }) { pkg ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("$pkg (not installed)", color = c.t2, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Checkbox(true, { settingsVm.update { it.withExcludedApp(pkg, false) } }, enabled = editable)
                }
            }
    }
}
