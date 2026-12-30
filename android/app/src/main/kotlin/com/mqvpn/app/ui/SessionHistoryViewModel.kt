// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.ui

import androidx.lifecycle.ViewModel
import com.mqvpn.app.history.MeasurementRecorder
import com.mqvpn.app.history.SessionRecord
import com.mqvpn.app.history.SessionRecorder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Read side of the session history; the app-scoped [SessionRecorder] does the recording. */
@HiltViewModel
class SessionHistoryViewModel @Inject constructor(
    private val recorder: SessionRecorder,
    val measurement: MeasurementRecorder,
) : ViewModel() {
    /** Finished sessions, newest first. */
    val history: StateFlow<List<SessionRecord>> = recorder.history

    val live: StateFlow<com.mqvpn.app.history.LiveSession?> = recorder.live

    fun clear() = recorder.clear()
}
