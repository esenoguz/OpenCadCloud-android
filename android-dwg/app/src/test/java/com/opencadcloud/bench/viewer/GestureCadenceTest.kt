package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class GestureCadenceTest {
    private val cadence = GestureCadence()
    private var time = 1_000_000_000L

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
