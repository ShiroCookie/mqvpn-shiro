// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import com.mqvpn.app.history.MeasurementRecorder.Ui
import com.mqvpn.app.ui.theme.MqColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Records a minute of each connection's figures as text to pass on. */
@Composable
internal fun MeasurementCard(m: MeasurementRecorder, c: MqColors) {
    val ui by m.ui.collectAsStateWithLifecycle()
    MeasurementCard(ui, m::start, m::stop, c)
}

@Composable
internal fun MeasurementCard(ui: Ui, onStart: () -> Unit, onStop: () -> Unit, c: MqColors) {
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
            Text("Record a measurement", color = c.text, fontSize = 16.sp)
            Text(
                when (ui) {
                    Ui.Idle -> "Writes down speed, delay and loss of each connection for a minute, as the phone and the server see them. Start it, then run a speed test."
                    is Ui.Running -> "Recording, ${ui.secondsLeft} s left. You can leave the app."
                    is Ui.Done -> "Ready. It names your phone model and some settings, but no server, addresses, networks or keys."
                },
                color = c.t2, fontSize = 13.sp, lineHeight = 19.sp,
            )
            if (failed) Text("Could not save the file.", color = c.errText, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (ui) {
                    Ui.Idle -> OutlinedButton(onStart) { Text("Record") }
                    is Ui.Running -> OutlinedButton(onStop) { Text("Stop") }
                    is Ui.Done -> {
                        OutlinedButton({
                            ctx.startActivity(Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, ui.text), "Measurement",
                            ))
                        }) { Text("Share") }
                        OutlinedButton({ saver.launch("mqvpn-measurement.txt") }) { Text("Save") }
                        OutlinedButton({ failed = false; onStart() }) { Text("Again") }
                    }
                }
            }
        }
    }
}
