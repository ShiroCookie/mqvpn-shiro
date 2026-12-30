// SPDX-License-Identifier: Apache-2.0
package com.mqvpn.app

import com.mqvpn.app.ui.calm
import com.mqvpn.app.ui.pathsChanged
import com.mqvpn.sdk.core.model.PathInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalmTest {
    private fun path(bytes: Long, status: Int = 1, handle: Long = 1) = PathInfo(handle, status, "wifi-1", bytes, 0, 10)

    @Test
    fun tenSamplesASecondBecomeOneAndTheLastOneArrives() = runTest {
        val f = MutableStateFlow(0)
        val seen = mutableListOf<Int>()
        val job = launch { f.calm().collect { seen += it } }
        runCurrent()
        repeat(50) { delay(100); f.value++ } // 5 s of traffic
        advanceTimeBy(2_000)
        assertTrue("${seen.size} emissions", seen.size in 5..7)
        assertEquals(50, seen.last())
        job.cancel()
    }

    @Test
    fun aPathChangeIsShownAtOnceButItsBytesWait() = runTest {
        val f = MutableStateFlow(listOf(path(0)))
        var shown = emptyList<PathInfo>()
        val job = launch { f.calm(urgent = ::pathsChanged).collect { shown = it } }
        runCurrent()
        f.value = listOf(path(5))
        runCurrent()
        assertEquals(0L, shown[0].bytesTx)
        f.value = listOf(path(5, status = 2))
        runCurrent()
        assertEquals(2, shown[0].status)
        f.value = emptyList()
        runCurrent()
        assertTrue(shown.isEmpty())
        job.cancel()
    }
}
