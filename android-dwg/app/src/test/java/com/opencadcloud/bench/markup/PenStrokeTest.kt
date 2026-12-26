package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PenStrokeTest {
    private val source = DraftBinding("file:test","v1","100:200:10")

    private fun p(x: Int, y: Int = 0) = MeasurePoint(x.toDouble(), y.toDouble())
    private val line = PenStroke(1, listOf(p(0), p(8)), 70)

    @Test fun tapAndFastSweepProduceTheSameGap() {
        val other = line.copy(points = listOf(p(0, 7), p(8, 7)))
        val original = listOf(line, other)
        for (path in listOf(listOf(p(4)), listOf(p(4, -4), p(4, 4)))) {
            val result = erasePenInk(original, path, 1.0)
            assertEquals(listOf(line.copy(points = listOf(p(0), p(3))),
                line.copy(points = listOf(p(5), p(8))), other), result)
            assertSame(other, result.last())
            assertEquals(listOf(p(0), p(8)), original.first().points)
            assertEquals(3, penWrites(source, result).size)
        }
    }

    @Test fun repeatedCrossingsLeaveSeparatePiecesInOrder() {
        val sweep = listOf(p(6,-3), p(6,3), p(2,3), p(2,-3), p(2,3))
        val pieces = erasePenInk(listOf(line), sweep, 1.0)
        assertEquals(listOf(listOf(p(0), p(1)), listOf(p(3), p(5)), listOf(p(7), p(8))),
            pieces.map { it.points })
        assertEquals(pieces, erasePenInk(pieces, sweep, 1.0))
    }

    @Test fun parallelSweepIncludesRoundEndsAndCanRemoveEntireStroke() {
        val ink = listOf(line)
        assertEquals(listOf(listOf(p(0), p(1)), listOf(p(7), p(8))),
            erasePenInk(ink, listOf(p(2), p(6)), 1.0).map { it.points })
        assertTrue(erasePenInk(ink, listOf(p(8), p(0)), 1.0).isEmpty())
        assertEquals(ink, erasePenInk(ink, listOf(p(4, 1)), 1.0))
        assertEquals(ink, erasePenInk(ink, listOf(p(0, 2), p(8, 2)), 1.0))
    }

    @Test fun cutsInterpolatePressureAndPreserveCornersAndDraft() {
        val stroke = line.copy(points = listOf(p(0), p(8), p(8, 4)),
            widths = listOf(1.0, 9.0, 2.0))
        val result = erasePenInk(listOf(stroke), listOf(p(4)), 1.0)
        assertEquals(listOf(1.0, 4.0), result.first().widths)
        assertEquals(listOf(p(5), p(8), p(8, 4)), result.last().points)
        assertEquals(listOf(6.0, 9.0, 2.0), result.last().widths)
        assertEquals(result, restorePen(penState(result)))
        assertEquals(listOf("PENWIDTHS 10.0 40.0","PENWIDTHS 60.0 90.0 20.0"),
            penWrites(source, result).map { it.note.substringAfter('\n') })
    }

    @Test fun erasingAtACornerDoesNotReconnectTheSides() {
        val stroke = line.copy(points = listOf(p(0), p(8), p(8, 4)))
        assertEquals(listOf(listOf(p(0), p(7)), listOf(p(8, 1), p(8, 4))),
            erasePenInk(listOf(stroke), listOf(p(8)), 1.0).map { it.points })
    }

    @Test fun penWeightsSurviveDraftRecoveryAndWriterEncoding() {
        val strokes = listOf(13,25,40,70,100).map { PenStroke(1,listOf(MeasurePoint(1.0,0.0),MeasurePoint(2.0,0.0)),it) }
        val state = penState(strokes)
        assertEquals(strokes,restorePen(state))
        state.getJSONArray("strokes").getJSONObject(0).remove("width")
        assertEquals(25,restorePen(state).first().width)
        assertEquals(listOf("PEN 13","PEN 25","PEN 40","PEN 70","PEN 100"),
            penWrites(source,strokes).map { it.note.substringAfter('\n') })
    }

    @Test fun allTwelvePickerWeightsRoundTripWithoutRounding() {
        val expected = listOf(15, 30, 50, 60, 70, 90, 100, 120, 140, 158, 200, 211)
        assertEquals(expected, penWidths)
        assertEquals(listOf("0.15", "0.30", "0.50", "0.60", "0.70", "0.90",
            "1.00", "1.2", "1.4", "1.58", "2", "2.11"), penWidths.map(::penWidthLabel))
        val points = listOf(MeasurePoint(1.0, 0.0), MeasurePoint(2.0, 0.0))
        val strokes = penWidths.map { PenStroke(1, points, it) }
        assertEquals(strokes, restorePen(penState(strokes)))
        assertEquals(expected.map { "PEN $it" }, penWrites(source, strokes).map { it.note.substringAfter('\n') })
    }

    @Test fun separateStrokesAndWorldCoordinates() {
        val a = PenStroke(1,listOf(MeasurePoint(0.0,0.0),MeasurePoint(1.0,-2.0)))
        val b = PenStroke(3,listOf(MeasurePoint(2.0,3.0),MeasurePoint(4.0,5.0)))
        val writes = penWrites(source,listOf(a,b))
        assertEquals(listOf(1,3),writes.map { it.color })
        assertTrue(writes[0].note.startsWith("1 0 "))
        assertTrue(writes[0].note.endsWith("2 100.0 200.0 110.0 180.0\nPEN 25"))
        assertTrue(writes[1].note.endsWith("2 120.0 230.0 140.0 250.0\nPEN 25"))
    }

    @Test fun longStrokesShareExactlyOneVertexAtWriterBoundary() {
        val writes = penWrites(source,listOf(PenStroke(5,(0..510).map { MeasurePoint(it.toDouble(),0.0) })))
        assertEquals(2,writes.size)
        val segments = writes.map { it.note.substringBefore('\n').split(" ").drop(4) }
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
