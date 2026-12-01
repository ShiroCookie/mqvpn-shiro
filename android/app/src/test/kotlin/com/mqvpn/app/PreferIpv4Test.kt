// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app

import com.mqvpn.sdk.network.PathBinder
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

/** A path socket must use the family of the shared server address (IPv4 when the server has one). */
class PreferIpv4Test {
    private fun a(s: String) = InetAddress.getByName(s)

    @Test
    fun `dns64 answer first still picks ipv4`() {
        assertEquals(a("203.0.113.7"), PathBinder.preferIpv4(listOf(a("64:ff9b::cb00:7107"), a("203.0.113.7"))))
    }

    @Test
    fun `ipv6 only server keeps ipv6`() {
        assertEquals(a("2001:db8::7"), PathBinder.preferIpv4(listOf(a("2001:db8::7"))))
    }
}
