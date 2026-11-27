// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import android.app.Application
import com.mqvpn.app.history.SessionRecorder
import com.mqvpn.sdk.network.TransportAvailability
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class MqvpnApplication : Application() {
    @Inject lateinit var transportAvailability: TransportAvailability
    @Inject lateinit var sessionRecorder: SessionRecorder

    override fun onCreate() {
        super.onCreate()
        // Never stopped: one passive callback is cheap and the UI needs it for the app's lifetime.
        transportAvailability.start()
        // Records VPN sessions for the Statistics history, with or without an open UI.
        sessionRecorder.start()
    }
}
