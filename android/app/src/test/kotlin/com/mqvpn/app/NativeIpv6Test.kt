// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.sdk.network.PathBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class NativeIpv6Test {
    private fun a(s: String) = InetAddress.getByName(s)

    @Test
    fun realAaaaIsTaken() {
        assertEquals(a("2001:db8:1::5"), PathBinder.nativeIpv6(listOf(a("203.0.113.7"), a("2001:db8:1::5"))))
    }

    @Test
    fun dns64SynthesizedIsNot() {
        // well-known prefix, and a carrier prefix that embeds the A record
        assertNull(PathBinder.nativeIpv6(listOf(a("64:ff9b::cb00:7107"))))
        assertNull(PathBinder.nativeIpv6(listOf(a("203.0.113.7"), a("2a01:598:a1::cb00:7107"))))
    }

    @Test
    fun noAaaaNoIpv6() {
        assertNull(PathBinder.nativeIpv6(listOf(a("203.0.113.7"))))
    }
}
