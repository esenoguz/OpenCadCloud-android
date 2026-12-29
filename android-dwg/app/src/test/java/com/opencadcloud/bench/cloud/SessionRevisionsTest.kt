package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class SessionRevisionsTest {
    private var token: String? = "original"
    private fun store() = SessionRevisions({ token }) { token = it }

    @Test fun localPhotosCannotAuthorizeAnAccountOrCrossLogin() {
        val pending = store()
        store().replace(null)
        var publications = 0
        pending.publishLocalPhotos { publications++ }
        assertFalse(pending.publishIfCurrent(null) { fail("Missing session") })
        store().replace("new-login")
        assertTrue(runCatching { pending.publishLocalPhotos { publications++ } }.isFailure)
        assertEquals(1, publications)
    }

    @Test fun staleReadOrSuccessfulRestoreCannotReplaceAnotherLogin() {
        val pending = store()
        store().replace("new-login")
        assertFalse(pending.replaceIfCurrent("original", "refreshed"))
        assertFalse(pending.replaceIfCurrent("original", null))
        assertFalse(pending.publishIfCurrent("original") { fail("Stale offline session") })
        assertEquals("new-login", token)
    }

    @Test fun logoutWinsBeforeRefreshAndBeforeUiPublication() {
        val pending = store()
        store().replace(null)
        assertFalse(pending.replaceIfCurrent("original", "late"))
        assertNull(token)
        store().replace("next")
        assertTrue(pending.replaceIfCurrent("next", "refreshed"))
        assertTrue(pending.publishIfCurrent("refreshed") {})
        store().replace(null)
        assertFalse(pending.publishIfCurrent("refreshed") { fail("Resurrected session") })
        assertFalse(pending.publishIfCurrent(null) { fail("Missing session") })
        assertNull(token)
    }
}
