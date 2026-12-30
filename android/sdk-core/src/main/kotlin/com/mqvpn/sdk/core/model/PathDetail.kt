// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.sdk.core.model

/** Transport figures of one live path; packet counts are for this path's life, loss is of what the phone sent. */
data class PathDetail(
    val handle: Long,
    val srttUs: Long,
    val minRttUs: Long,
    /** Congestion window: how many bytes may be on the way unacknowledged. */
    val cwnd: Long,
    val inFlight: Long,
    val pktSent: Long,
    val pktRecv: Long,
    val pktLost: Long,
)
