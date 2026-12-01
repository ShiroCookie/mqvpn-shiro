// SPDX-License-Identifier: Apache-2.0
package org.mqvpn.tabproxy

/** The Rust core (rust/src/lib.rs, tun2proxy). */
object Native {
    init {
        System.loadLibrary("tabproxy")
    }

    /** Blocks until [stop]; [args] is a tun2proxy command line. 0 = stopped normally. */
    external fun run(args: String, mtu: Int): Int
    external fun stop(): Int
    /** [tx, rx] bytes since [run]. */
    external fun traffic(): LongArray
    /** Last log lines. */
    external fun log(): String
}
