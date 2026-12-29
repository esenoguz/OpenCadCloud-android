package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class GestureCadenceTest {
    private val cadence = GestureCadence()
    private var time = 1_000_000_000L

    @Test fun delayedSubmissionsUseShortDeadlinesUntilStable() {
        repeat(3) { move(8) }
        val period = 1000f / 60
        cadence.submitted(1000, period)
        assertTrue(cadence.waitForVsync)
        cadence.submitted(1033, period)
        assertFalse(cadence.waitForVsync)
        assertTrue(move(8))
        assertTrue(cadence.smooth(4f, 0f))
        assertEquals(cadence.deadline(1033, period), cadence.watchdog(1033, period))
        repeat(23) { cadence.submitted(1049L + it * 16, period) }
        assertFalse(cadence.waitForVsync)
        cadence.submitted(1417, period)
        assertTrue(cadence.waitForVsync)
        assertTrue(move(8))
        cadence.submitted(1450, period)
        cadence.reset()
        assertTrue(cadence.waitForVsync)
    }

    @Test fun missedFramesShortenTheWatchdogUntilRecovery() {
        for (hz in listOf(60, 90, 120, 144)) {
            val period = 1000f / hz
            val normal = cadence.watchdog(100L, period)
            assertTrue(normal >= 100L + period.toLong())
            cadence.observe(8, period)
            assertTrue(cadence.watchdog(100L, period) < normal)
            assertFalse(cadence.smooth(2f, 1f))
            repeat(5) { cadence.observe(1, period) }
            assertEquals(normal, cadence.watchdog(100L, period))
            cadence.reset()
        }
    }

    @Test fun reversalBypassesSmoothingWithoutCarryingAcrossGestures() {
        assertTrue(cadence.smooth(5f, 2f))
        cadence.smooth(0f, 0f)
        assertFalse(cadence.smooth(-3f, -1f))
        assertTrue(cadence.smooth(-2f, -1f))
        cadence.reset()
        assertTrue(cadence.smooth(2f, 1f))
    }

    @Test fun batchedDeliveryKeepsCoalescingButAvoidsASecondVsync() {
        repeat(6) { move(8) }
        assertTrue(cadence.waitForVsync)
        assertTrue(move(16))
        assertFalse(cadence.waitForVsync)
        assertEquals(110L, cadence.watchdog(100, 1000f / 60))
    }

    private fun move(ms: Int, hz: Int = 60): Boolean {
        time += ms * 1_000_000L
        return cadence.paced(time, 1000f / hz)
    }

    @Test fun displayRateAndIsolatedBurstsStayImmediate() {
        repeat(10) {
            assertFalse(move(17))
            assertFalse(move(8))
            assertFalse(move(16))
        }
    }

    @Test fun fastStreamCoalescesUntilPauseOrRelease() {
        assertFalse(move(8))
        assertFalse(move(8))
        repeat(20) { assertTrue(move(8)) }
        assertTrue(move(17))
        assertFalse(move(40))
        assertFalse(move(8))
        assertTrue(move(8))
        cadence.reset()
        assertFalse(move(8))
    }

    @Test fun adaptsToDisplayRefresh() {
        repeat(10) { assertFalse(move(8, 120)) }
        assertFalse(move(4, 120))
        assertTrue(move(4, 120))
    }
    @Test fun deadlineCountsDriverTimeAndScalesWithRefresh() {
        assertEquals(110L, cadence.deadline(100L, 1000f / 60))
        assertEquals(107L, cadence.deadline(100L, 1000f / 90))
        assertEquals(105L, cadence.deadline(100L, 1000f / 120))
        assertEquals(123L, cadence.deadline(100L, 1000f / 30))
    }
}
