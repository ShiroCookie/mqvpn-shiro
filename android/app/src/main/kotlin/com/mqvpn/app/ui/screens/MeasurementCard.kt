// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mqvpn.app.history.MeasurementRecorder
import com.mqvpn.app.history.MeasurementRecorder.Test
import com.mqvpn.app.history.MeasurementRecorder.Ui
import com.mqvpn.app.ui.theme.MqColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Speed test to the server, and a record of each connection's figures as text to pass on. */
@Composable
internal fun MeasurementCard(m: MeasurementRecorder, c: MqColors) {
    val ui by m.ui.collectAsStateWithLifecycle()
    MeasurementCard(ui, m::start, m::stop, c)
}

@Composable
internal fun MeasurementCard(ui: Ui, onStart: (Test?) -> Unit, onStop: () -> Unit, c: MqColors) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = (ui as? Ui.Done)?.text
        if (uri != null && text != null) scope.launch {
            failed = !withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) } }.isSuccess
            }
        }
    }
    MqCard(padding = PaddingValues14) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Speed test and measurement", color = c.text, fontSize = 16.sp)
            Text(
                when (ui) {
                    Ui.Idle -> "The speed test measures to your server: quick takes 10 s, full adds each line alone and takes about a minute. " +
                        "On fast lines the full test uses 1 to 3 GB, partly cellular. " +
                        "Each test is recorded, to share afterwards. " +
                        "Record alone writes down speed, delay and loss of each line for a minute while you use another app."
                    is Ui.Running -> (ui.doing ?: "Recording") + ", ${ui.secondsLeft} s left. You can leave the app."
                    is Ui.Done -> "Ready. It names your phone model and some settings, but no server, addresses, networks or keys."
                },
                color = c.t2, fontSize = 13.sp, lineHeight = 19.sp,
            )
            if (ui is Ui.Done) ui.speed.forEach { Text(it, color = c.text, fontSize = 14.sp) }
            if (failed) Text("Could not save the file.", color = c.errText, fontSize = 13.sp)
            // three buttons do not fit side by side on every phone
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (ui) {
                    Ui.Idle -> Starts(onStart)
                    is Ui.Running -> {
                        if (ui.doing == null) Tests(onStart)
                        OutlinedButton(onStop) { Text("Stop") }
                    }
                    is Ui.Done -> {
                        OutlinedButton({
                            ctx.startActivity(Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, ui.text), "Measurement",
                            ))
                        }) { Text("Share") }
                        OutlinedButton({ saver.launch("mqvpn-measurement.txt") }) { Text("Save") }
                    }
                }
            }
            if (ui is Ui.Done) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Starts { failed = false; onStart(it) }
            }
        }
    }
}

@Composable
private fun Starts(onStart: (Test?) -> Unit) {
    Tests(onStart)
    OutlinedButton({ onStart(null) }) { Text("Record") }
}

@Composable
private fun Tests(onStart: (Test?) -> Unit) {
    OutlinedButton({ onStart(Test.SHORT) }) { Text("Quick test") }
    OutlinedButton({ onStart(Test.FULL) }) { Text("Full test") }
}
