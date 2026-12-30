// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui.components

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mqvpn.app.ui.theme.LocalMqColors

/** Shown where the UI refuses to turn off the last enabled connection (backs DemoSettings.pathPolicyValid). */
const val LAST_PATH_CAPTION = "Keep at least one connection on."

/** A tappable word ("Manage", "Clear"): looks like text, but with a finger-sized target. */
@Composable
fun LinkText(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = LocalMqColors.current.accent, fontSize = 14.sp, fontWeight = FontWeight.Medium) }
}

/** Keeps a page readable on tablets and in landscape: centred, at most [PAGE_WIDTH] wide. */
@Composable
fun PageWidth(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = PAGE_WIDTH)) { content() }
    }
}

private val PAGE_WIDTH = 640.dp

/** Small uppercase section heading (desktop sectionLabel). */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), color = LocalMqColors.current.t2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.5.sp, modifier = modifier.padding(horizontal = 4.dp).semantics { heading() },
    )
}

@Composable
fun Hairline() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalMqColors.current.sep))
}

/**
 * Desktop toggleRow: title + caption and a trailing switch. [onOpen] makes the text part a
 * link to a detail screen (stays tappable while the switch is locked).
 */
@Composable
fun ToggleRow(
    title: String,
    caption: String?,
    on: Boolean,
    enabled: Boolean,
    last: Boolean,
    onOpen: (() -> Unit)? = null,
    onToggle: (Boolean) -> Unit,
) {
    val c = LocalMqColors.current
    Column {
        // Without a page behind it the whole row is the switch: one big target, read as one item.
        val whole = if (onOpen == null) Modifier.toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onToggle) else Modifier
        Row(Modifier.fillMaxWidth().then(whole).padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.weight(1f).then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = c.text, fontSize = 14.sp)
                    if (caption != null) Text(caption, color = c.t2, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 2.dp))
                }
                if (onOpen != null) Text("›", color = c.t2, fontSize = 18.sp, modifier = Modifier.padding(start = 8.dp))
            }
            if (onOpen == null) Switch(on, null, enabled = enabled)
            else Switch(on, onToggle, Modifier.semantics { contentDescription = title }, enabled = enabled)
        }
        if (!last) Hairline()
    }
}

/** Opens a page; [alert] replaces the caption when something behind it needs fixing. */
@Composable
fun NavRow(title: String, caption: String, alert: String? = null, onOpen: () -> Unit) {
    val c = LocalMqColors.current
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 14.sp)
            Text(alert ?: caption, color = if (alert != null) c.errText else c.t2, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 2.dp))
        }
        Text("›", color = c.t2, fontSize = 18.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

/** Detail pages are NavHost destinations outside the shell Scaffold, so they apply the insets themselves. */
@Composable
fun DetailScreen(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    PageWidth(Modifier.background(LocalMqColors.current.win).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            DetailHead(title, onBack)
            content()
        }
    }
}

/** [DetailScreen] for long lists: only the rows on screen are built. */
@Composable
fun DetailList(title: String, onBack: () -> Unit, content: LazyListScope.() -> Unit) {
    PageWidth(Modifier.background(LocalMqColors.current.win).windowInsetsPadding(WindowInsets.safeDrawing)) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)) {
            item { Column(Modifier.padding(bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { DetailHead(title, onBack) } }
            content()
        }
    }
}

@Composable
private fun DetailHead(title: String, onBack: () -> Unit) {
    val c = LocalMqColors.current
    TextButton(onBack) { Text("‹ Back", color = c.accent, fontSize = 15.sp) }
    Text(title, color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
}
