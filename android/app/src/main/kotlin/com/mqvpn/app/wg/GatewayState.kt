// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app.wg

/**
 * Which gateway is wanted and how many devices the running one serves. The start answers later,
 * on another thread: an answer for a gateway that was stopped or replaced meanwhile changes nothing.
 */
class GatewayState<T : Any> {
    private var wanted: T? = null

    /** Devices of the running gateway, 0 = none (yet). */
    @Volatile
    var devices = 0
        private set

    /** True = start it; false = this very gateway already runs or is starting. */
    @Synchronized
    fun begin(want: T): Boolean {
        if (wanted == want) return false
        wanted = want
        return true
    }

    /** The start's answer; [n] = devices, 0 = it failed (the next connect tries again). */
    @Synchronized
    fun started(want: T, n: Int) {
        if (wanted !== want) return
        devices = n
        if (n == 0) wanted = null
    }

    /** True = there is one to stop, also when it is only starting. */
    @Synchronized
    fun stop(): Boolean {
        val had = wanted != null
        wanted = null
        devices = 0
        return had
    }
}
