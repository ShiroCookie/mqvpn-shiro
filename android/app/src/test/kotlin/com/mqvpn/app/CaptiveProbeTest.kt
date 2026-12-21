// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.service.CaptiveProbe
import com.mqvpn.app.service.CaptiveProbe.Result
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptiveProbeTest {
    private val google = "http://connectivitycheck.gstatic.com/generate_204"
    private val apple = "http://captive.apple.com/hotspot-detect.html"
    private val firefox = "http://detectportal.firefox.com/success.txt"

    @Test
    fun checkPagesComingThroughAreOpen() {
        assertEquals(Result.Open, CaptiveProbe.classify(google, 204, null, ""))
        assertEquals(
            Result.Open,
            CaptiveProbe.classify(apple, 200, null, "<HTML><HEAD><TITLE>Success</TITLE></HEAD><BODY>Success</BODY></HTML>"),
        )
        assertEquals(Result.Open, CaptiveProbe.classify(firefox, 200, null, "success\n"))
    }

    @Test
    fun redirectIsPortalWithAbsoluteUrl() {
        assertEquals(
            Result.Portal("https://login.hotspot.example/start?x=1"),
            CaptiveProbe.classify(apple, 302, "https://login.hotspot.example/start?x=1", ""),
        )
        assertEquals(
            Result.Portal("http://captive.apple.com/login"),
            CaptiveProbe.classify(apple, 302, "/login", ""),
        )
    }

    @Test
    fun otherPageInPlaceIsPortal() {
        assertEquals(Result.Portal(apple), CaptiveProbe.classify(apple, 200, null, "<html>Willkommen im WLAN</html>"))
        assertEquals(Result.Portal(google), CaptiveProbe.classify(google, 200, null, "<html>login</html>"))
    }

    @Test
    fun authenticationRequiredIsPortal() {
        assertEquals(Result.Portal(google), CaptiveProbe.classify(google, 511, null, ""))
    }

    @Test
    fun errorsAreUnknown() {
        assertEquals(Result.Unknown, CaptiveProbe.classify(apple, 302, null, ""))
        assertEquals(Result.Unknown, CaptiveProbe.classify(apple, 503, null, "busy"))
        assertEquals(Result.Unknown, CaptiveProbe.classify(google, 200, null, ""))
        assertEquals(Result.Unknown, CaptiveProbe.classify("http://other.example/", 204, null, ""))
    }
}
