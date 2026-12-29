package com.opencadcloud.bench

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinAdmissionTest {
    @Test fun onlyMatchingOrQueuedRevisionsCanOpenTheForm() {
        val link = mapOf("_owner" to "user", "_project" to "p", "_version" to "v", "_syncedHash" to "old")
        assertFalse(RecordWorkflow.canOpenPinnedRecord(emptyMap(), "user", "new"))
        assertTrue(RecordWorkflow.canOpenPinnedRecord(link, "user", "old"))
        assertFalse(RecordWorkflow.canOpenPinnedRecord(link, "user", "new"))
        val queued = link + ("_queuedHash" to "new")
        assertTrue(RecordWorkflow.canOpenPinnedRecord(queued, "user", "new"))
        assertFalse(RecordWorkflow.canOpenPinnedRecord(queued, "other", "new"))
    }
}
