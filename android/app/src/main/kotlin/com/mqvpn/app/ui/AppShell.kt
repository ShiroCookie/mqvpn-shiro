// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui

import com.mqvpn.app.ui.theme.MqTokens
import com.mqvpn.app.ui.components.PageWidth
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import kotlinx.coroutines.delay
import com.mqvpn.app.data.ApplyKind
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.mqvpn.app.data.DemoSettings
import com.mqvpn.app.data.ServerAddressField
import com.mqvpn.app.ui.screens.AdvancedScreen
import com.mqvpn.app.ui.screens.BackupScreen
import com.mqvpn.app.ui.screens.HomeScreen
import com.mqvpn.app.ui.screens.HotspotScreen
import com.mqvpn.app.ui.screens.NetworkScreen
import com.mqvpn.app.ui.screens.WifiLoginScreen
import com.mqvpn.app.ui.screens.AppsBypassScreen
import com.mqvpn.app.ui.screens.WgGatewayScreen
import com.mqvpn.app.ui.screens.HybridDetailScreen
import com.mqvpn.app.ui.screens.RedundantDetailScreen
import com.mqvpn.app.ui.screens.ReorderDetailScreen
import com.mqvpn.app.ui.screens.PathsScreen
import com.mqvpn.app.ui.screens.SettingsScreen
import com.mqvpn.app.ui.screens.SetupScreen
import com.mqvpn.app.ui.screens.StatsScreen
import com.mqvpn.app.ui.theme.LocalMqColors

enum class Tab(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Filled.Home),
    PATHS("Paths", Icons.Filled.Menu),
    STATS("Stats", Icons.Filled.BarChart),
    SETTINGS("Settings", Icons.Filled.Settings),
}

fun startDestination(settings: DemoSettings): String =
    if (settings.serverAddress.isBlank()) "setup" else "main"

@Composable
fun AppShell(vm: MqvpnViewModel, settingsVm: SettingsViewModel, nav: NavHostController) {
    LifecycleStartEffect(vm) {
        vm.setVisible(true)
        onStopOrDispose { vm.setVisible(false) }
    }
    // Wait for the persisted settings so an upgrader is never routed to Setup by defaults.
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val loadError by settingsVm.loadError.collectAsStateWithLifecycle()
    val settings = draft ?: run {
        loadError?.let { LoadErrorScreen(it, settingsVm::retryLoad) }
        return
    }
    // Frozen at first load: saving a server later must not re-route the live NavHost.
    val start = rememberSaveable { startDestination(settings) }
    val prompt by settingsVm.linkPrompt.collectAsStateWithLifecycle()
    val editable by settingsVm.isEditable.collectAsStateWithLifecycle()
    // Pages switch at once: the default is a 700 ms cross-fade of two full pages.
    NavHost(
        nav, startDestination = start,
        enterTransition = { EnterTransition.None }, exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None }, popExitTransition = { ExitTransition.None },
    ) {
        composable("setup") {
            SetupScreen(vm, settingsVm, onDone = {
                // Never leave a dead Setup in the back stack; singleTop avoids a duplicate "main" when re-run from Settings.
                nav.navigate("main") { popUpTo("setup") { inclusive = true }; launchSingleTop = true }
            }, onRestore = { nav.navigate("restore") })
        }
        composable("main") { MainTabs(vm, settingsVm, nav) }
        val back: () -> Unit = { nav.popBackStack() }
        val open: (String) -> Unit = { nav.navigate(it) }
        fun page(route: String, content: @Composable () -> Unit) =
            composable(route) { SettingsPage(vm, settingsVm, content) }
        page("hotspot") { HotspotScreen(settingsVm, open, back) }
        page("wifiLogin") { WifiLoginScreen(settingsVm, back) }
        page("network") { NetworkScreen(settingsVm, open, back) }
        page("advanced") { AdvancedScreen(vm, settingsVm, open, back) }
        page("backup") { BackupScreen(settingsVm, onBack = back, onRestored = back) }
        composable("restore") {
            BackupScreen(settingsVm, onBack = back, restoreOnly = true, onRestored = {
                nav.navigate("main") { popUpTo("setup") { inclusive = true }; launchSingleTop = true }
            })
        }
        page("reorderDetail") { ReorderDetailScreen(settingsVm, onBack = back) }
        page("redundantDetail") { RedundantDetailScreen(settingsVm, onBack = back) }
        page("wgGateway") { WgGatewayScreen(settingsVm, onBack = back) }
        page("appsBypass") { AppsBypassScreen(settingsVm, onBack = back) }
        page("hybridDetail") { HybridDetailScreen(settingsVm, onBack = back) }
    }
    prompt?.let {
        LinkPromptDialog(
            it,
            current = settings.takeIf { s -> s.serverAddress.isNotBlank() }
                ?.let { s -> ServerAddressField.format(s.serverAddress, s.serverPort) },
            canApply = editable, onConfirm = settingsVm::confirmLink, onDismiss = settingsVm::dismissLink,
        )
    }
}

@Composable
private fun MainTabs(vm: MqvpnViewModel, settingsVm: SettingsViewModel, nav: NavHostController) {
    val c = LocalMqColors.current
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    // Back goes to Home first, from there out of the app.
    BackHandler(enabled = tab != Tab.HOME) { tab = Tab.HOME }
    Scaffold(
        containerColor = c.win,
        bottomBar = {
          Column {
            ApplyBar(vm, settingsVm)
            NavigationBar(containerColor = c.card) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { androidx.compose.material3.Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = c.accent, selectedTextColor = c.accent,
                            unselectedIconColor = c.t2, unselectedTextColor = c.t2,
                            indicatorColor = c.fill,
                        ),
                    )
                }
            }
          }
        },
    ) { pad ->
        val banner by vm.banner.collectAsStateWithLifecycle()
        Column(Modifier.padding(pad)) {
            banner?.let { b ->
                Text(
                    b.text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp,
                    modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp)
                        .clip(RoundedCornerShape(10.dp)).background(if (b.tone == Tone.OK) MqTokens.light.okText else MqTokens.light.warnText)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            val m = Modifier
            PageWidth(Modifier.weight(1f)) { when (tab) {
                Tab.HOME -> HomeScreen(vm, settingsVm, { tab = Tab.PATHS }, { tab = Tab.SETTINGS }, m)
                Tab.PATHS -> PathsScreen(vm, settingsVm, m)
                Tab.STATS -> StatsScreen(vm, settingsVm, { tab = Tab.HOME }, m)
                Tab.SETTINGS -> SettingsScreen(vm, settingsVm, { nav.navigate(it) }, { tab = Tab.PATHS }, m)
            } }
        }
    }
}

/** A page behind Settings: with the apply bar, or a change made here would wait until the user goes back. */
@Composable
private fun SettingsPage(vm: MqvpnViewModel, settingsVm: SettingsViewModel, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(LocalMqColors.current.win)) {
        Box(Modifier.weight(1f)) { content() }
        ApplyBar(vm, settingsVm, Modifier.navigationBarsPadding())
    }
}

/**
 * Settings changed during a session: shows what applying takes and applies
 * (auto: a moment after the last edit, so typing in a field does not
 * reconnect on every key).
 */
@Composable
private fun ApplyBar(vm: MqvpnViewModel, settingsVm: SettingsViewModel, modifier: Modifier = Modifier) {
    val c = LocalMqColors.current
    val kind by settingsVm.pendingApply.collectAsStateWithLifecycle()
    val draft by settingsVm.draft.collectAsStateWithLifecycle()
    val d = draft ?: return
    if (kind == ApplyKind.NONE) return
    val auto = d.autoApply
    LaunchedEffect(d, kind, auto) {
        if (auto) {
            delay(if (kind == ApplyKind.PROXY) 800 else AUTO_APPLY_DELAY_MS)
            vm.apply(d)
        }
    }
    Row(
        Modifier.fillMaxWidth().background(c.accent.copy(alpha = 0.12f)).then(modifier).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            when {
                kind == ApplyKind.PROXY -> "Proxy settings changed – applying without a reconnect…"
                auto -> "Settings changed – reconnecting in a moment…"
                else -> "Settings changed – apply with a short reconnect"
            },
            color = c.text, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f),
        )
        Button(
            onClick = { vm.apply(d) },
            colors = ButtonDefaults.buttonColors(containerColor = c.accent),
            shape = RoundedCornerShape(10.dp),
        ) { Text(if (auto) "Now" else "Apply", fontSize = 14.sp) }
    }
}

private const val AUTO_APPLY_DELAY_MS = 2500L

/** Shown instead of a blank window when the stored settings cannot be read. */
@Composable
private fun LoadErrorScreen(message: String, onRetry: () -> Unit) {
    val c = LocalMqColors.current
    Column(
        // Scrolls so a long message can never push the only way out off a short window.
        Modifier.fillMaxSize().background(c.win).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Couldn't load your settings", color = c.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Text(
            message, color = c.t2, fontSize = 14.sp, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp, bottom = 20.dp),
        )
        Button(
            onRetry, shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = Color.White),
        ) { Text("Try again", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
    }
}
