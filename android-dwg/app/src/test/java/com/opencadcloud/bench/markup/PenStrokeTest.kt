package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PenStrokeTest {
    private val source = DraftBinding("file:test","v1","100:200:10")

    @Test fun eraseTestsStrokeInteriorAndSweepsWithoutTouchingOtherInk() {
        val line = PenStroke(1,listOf(MeasurePoint(-5.0,0.0),MeasurePoint(5.0,0.0)))
        assertTrue(line.hitBy(listOf(MeasurePoint(0.0,.05)),.1))
        assertTrue(line.hitBy(listOf(MeasurePoint(0.0,-1.0),MeasurePoint(0.0,1.0)),.1))
        assertFalse(line.hitBy(listOf(MeasurePoint(6.0,0.0)),.1))
        assertFalse(line.hitBy(listOf(MeasurePoint(0.0,1.0),MeasurePoint(2.0,1.0)),.1))
    }

    @Test fun penWeightsSurviveDraftRecoveryAndWriterEncoding() {
        val strokes = penWidths.map { PenStroke(1,listOf(MeasurePoint(1.0,0.0),MeasurePoint(2.0,0.0)),it) }
        val state = penState(strokes)
        assertEquals(strokes,restorePen(state))
        state.getJSONArray("strokes").getJSONObject(0).remove("width")
        assertEquals(25,restorePen(state).first().width)
        assertEquals(listOf("PEN 13","","PEN 40","PEN 70","PEN 100"),
            penWrites(source,strokes).map { it.note.substringAfter('\n') })
    }

    @Test fun separateStrokesAndWorldCoordinates() {
        val a = PenStroke(1,listOf(MeasurePoint(0.0,0.0),MeasurePoint(1.0,-2.0)))
        val b = PenStroke(3,listOf(MeasurePoint(2.0,3.0),MeasurePoint(4.0,5.0)))
        val writes = penWrites(source,listOf(a,b))
        assertEquals(listOf(1,3),writes.map { it.color })
        assertTrue(writes[0].note.startsWith("1 0 "))
        assertTrue(writes[0].note.trim().endsWith("2 100.0 200.0 110.0 180.0"))
        assertTrue(writes[1].note.trim().endsWith("2 120.0 230.0 140.0 250.0"))
    }

    @Test fun longStrokesShareExactlyOneVertexAtWriterBoundary() {
        val writes = penWrites(source,listOf(PenStroke(5,(0..510).map { MeasurePoint(it.toDouble(),0.0) })))
        assertEquals(2,writes.size)
        val segments = writes.map { it.note.trim().split(" ").drop(4) }
        assertTrue(segments.all { it.size == 512 })
        assertEquals(segments.first().takeLast(2),segments.last().take(2))
        assertEquals("5200.0",segments.last()[510])
    }

    @Test fun simplifyPreservesCornersAndClosedLoop() {
        val p = listOf(MeasurePoint(0.0,0.0), MeasurePoint(.5,.001), MeasurePoint(1.0,0.0),
            MeasurePoint(1.0,1.0), MeasurePoint(0.0,0.0))
        assertEquals(p.filterIndexed { i,_ -> i != 1 },simplifyPen(p,.01))
    }

    @Test fun savedDraftDoesNotReplayAfterCommit() {
        val strokes = listOf(PenStroke(1,listOf(MeasurePoint(0.0,0.0),MeasurePoint(1.0,1.0))))
        val raw = DraftSession.wrap(source,penState(strokes))
        assertEquals(strokes,restorePen(DraftSession.restore(source,raw)))
        val tx = org.json.JSONObject().put("from","v1").put("to","v2").put("clearCurrent",penState(strokes))
            .put("submitted",org.json.JSONArray())
        val state = requireNotNull(DraftSession.restore(source.copy(revision="v2"),raw,tx.toString()))
        assertTrue(restorePen(state).isEmpty())
    }
}
