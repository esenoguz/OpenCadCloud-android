package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class UploadRevisionGuardTest {
    @Test fun validatesChangesAndRejectsLogout() {
        val guard = UploadRevisionGuard()
        var calls = 0
        repeat(2048) { assertFalse(guard.cancelled(0, "a") { calls++; false }) }
        assertEquals(1, calls)
        assertTrue(guard.cancelled(1, "a") { true })
        assertTrue(guard.cancelled(0, "b") { true })
        assertTrue(guard.cancelled(0, null) { false })
        assertFalse(guard.cancelled(1, "a") { calls++; false })
        assertEquals(2, calls)
    }
}
