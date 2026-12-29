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

    @Test fun recoveredMarkupPreservesARecoloredDraftAndTheSelectedColor() {
        val snapshot = JSONObject().put("note", "work").put("points", JSONArray())
        val commit = JSONObject().put("from", binding.revision).put("to", "saved")
            .put("frame", binding.frame).put("job", "job").put("markupColor", 2)
            .put("submitted", JSONArray()).put("clearCurrent", snapshot).toString()
        fun recover(color: Int): JSONObject {
            val raw = DraftSession.wrap(binding, JSONObject(snapshot.toString()).put("color", color))
            val next = DraftSession.afterCopy(binding, raw, commit, "saved", "job")
            return requireNotNull(DraftSession.restore(binding, next))
        }
        assertEquals("work", recover(3).getString("note"))
        assertEquals(3, recover(3).getInt("color"))
        val saved = recover(2)
        assertFalse(saved.has("note"))
        assertEquals(2, saved.getInt("color"))
    }

    @Test fun publishedForkConsumesOnlyTheMatchingPenSnapshot() {
        val snapshot = JSONObject().put("strokes", JSONArray().put("A"))
        val commit = JSONObject().put("from", binding.revision).put("to", "saved")
            .put("frame", binding.frame).put("job", "first-save")
            .put("submitted", JSONArray()).put("clearCurrent", snapshot).toString()
        val state = JSONObject(snapshot.toString()).put("color", 2)
        val raw = DraftSession.wrap(binding, state)
        fun remaining(input: String, job: String = "first-save", hash: String = "saved") =
            DraftSession.afterCopy(binding, input, commit, hash, job)
        val result = requireNotNull(DraftSession.restore(binding, remaining(raw)))
        assertFalse(result.has("strokes"))
        assertEquals(2, result.getInt("color"))
        assertNull(remaining(raw, job = "different-save"))
        assertNull(remaining(raw, hash = "different-output"))
        assertNull(remaining(DraftSession.wrap(binding.copy(uri = "other"), state)))
        assertNull(remaining(DraftSession.wrap(binding.copy(frame = "other"), state)))
        state.getJSONArray("strokes").put("B")
        val changed = remaining(DraftSession.wrap(binding, state))
        assertEquals(state.getJSONArray("strokes").toString(),
            DraftSession.restore(binding, changed)!!.getJSONArray("strokes").toString())
    }

    @Test fun publishedForkPreservesLaterQueuedNotes() {
        val second = mark.copy(note = "B")
        val state = JSONObject().put("pending", JSONArray()
            .put(DraftSession.markup(mark)).put(DraftSession.markup(second)))
        val commit = JSONObject().put("from", binding.revision).put("to", "saved")
            .put("frame", binding.frame).put("job", "first-save")
            .put("submitted", JSONArray().put(DraftSession.markup(mark))).toString()
        val raw = DraftSession.wrap(binding, state)
        val next = DraftSession.afterCopy(binding, raw, commit, "saved", "first-save")
        assertEquals(listOf(second), DraftSession.pendingMarkups(DraftSession.restore(binding, next)))
    }

    @Test fun committedCloudOnlyConsumesMatchingEditorAndGeometry() {
        val world = doubleArrayOf(10.0, 20.0, 30.0, 40.0)
        val editor = JSONObject().put("handle", "50").put("rect", JSONArray(world.toList()))
        val state = JSONObject().put("editing", editor).put("note", " Bölüm 2 ")
            .put("points", JSONArray()).put("color", 3).put("mtext", false)
        fun matches(id: Long = 0x50L, note: String = "Bölüm 2", color: Int = 3) =
            DraftSession.matchesCloudEdit(state, "0.0:0.0:10.0", id, note, color, world)
        assertEquals(true, matches())
        assertEquals(false, matches(id = 50L))
        assertEquals(false, matches(note = "Other"))
        assertEquals(false, matches(color = 1))
        state.put("points", DraftSession.points(listOf(MeasurePoint(4.0, 6.0), MeasurePoint(1.0, 2.0))))
        assertEquals(true, matches())
        state.put("points", DraftSession.points(listOf(MeasurePoint(2.0, 6.0), MeasurePoint(1.0, 2.0))))
        assertEquals(false, matches())
        state.remove("editing")
        assertEquals(false, matches())
    }

    @Test fun currentDraftRespectsItemAndByteLimits() {
        val pending = JSONArray()
        repeat(DraftSession.MAX_MARKUPS) { pending.put(DraftSession.markup(mark.copy(note = "Note $it"))) }
        val state = JSONObject().put("pending", pending)
        val raw = DraftSession.wrap(binding, state)
        val recovered = DraftSession.pendingMarkups(DraftSession.restore(binding, raw))
        assertEquals(DraftSession.MAX_MARKUPS, recovered.size)
        assertEquals("Note 255", recovered.last().note)
        pending.put(DraftSession.markup(mark))
        assertThrows(IllegalArgumentException::class.java) { DraftSession.pendingMarkups(state) }
        val tooLarge = "x".repeat(DraftSession.MAX_BYTES + 1)
        assertNull(DraftSession.restore(binding, tooLarge))
        assertThrows(IllegalArgumentException::class.java) {
            DraftSession.wrap(binding, JSONObject().put("note", tooLarge))
        }
    }
}
