package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DraftRecoveryTest {
    private val binding = DraftBinding("file:///draft.dwg", "first", "10:20:30")
    private val mark = MarkupDraft(MeasurePoint(0.0, 0.0), MeasurePoint(1.0, 1.0), "Note", 1)

    @Test fun recoverOnlyTheExactArchivedRevisionAndFrame() {
        val displaced = DraftSession.wrap(binding, JSONObject().put("note", "original"))
        val active = DraftSession.wrap(binding.copy(revision = "other"), JSONObject().put("note", "new"))
        val restored = DraftSession.recover(binding, active, null) { displaced }
        assertEquals("original", restored?.getString("note"))
        for (wrong in listOf(binding.copy(uri = "file:///other.dwg"), binding.copy(frame = "0:0:1"),
            binding.copy(revision = "unknown"))) {
            assertNull(DraftSession.recover(wrong, active, null) { displaced })
        }
    }

    @Test fun aVerifiedCommitTakesPriorityOverAnArchivedCopyAndDoesNotDuplicateEdits() {
        val pending = JSONArray().put(DraftSession.markup(mark)).put(DraftSession.markup(mark.copy(note = "B")))
        val raw = DraftSession.wrap(binding, JSONObject().put("pending", pending))
        val transaction = JSONObject().put("from", binding.revision).put("to", "next")
            .put("submitted", JSONArray().put(DraftSession.markup(mark)))
        val current = DraftSession.recover(binding.copy(revision = "next"), raw, transaction.toString()) {
            error("A valid commit must take precedence")
        }
        assertEquals(listOf(mark.copy(note = "B")), DraftSession.pendingMarkups(current))
    }

    @Test fun oldManualBatchesAboveTheImportLimitRemainReadableWithinTheByteBudget() {
        val pending = JSONArray()
        repeat(DraftSession.MAX_MARKUPS + 1) { pending.put(DraftSession.markup(mark.copy(note = "Note $it"))) }
        val raw = DraftSession.wrap(binding, JSONObject().put("pending", pending))
        val recovered = DraftSession.pendingMarkups(DraftSession.restore(binding, raw))
        assertEquals(257, recovered.size)
        assertEquals("Note 256", recovered.last().note)
        val tooLarge = "x".repeat(DraftSession.MAX_BYTES + 1)
        assertNull(DraftSession.restore(binding, tooLarge))
        assertThrows(IllegalArgumentException::class.java) {
            DraftSession.wrap(binding, JSONObject().put("note", tooLarge))
        }
    }
}
