package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PenPressureTest {
    private val samples = PenPressure()
    private val binding = DraftBinding("file:test", "v1", "100:200:10")

    @Test fun noPressureAndFingerAlwaysUseSelectedLineweight() {
        for (device in listOf(null, 9)) {
            samples.begin(device, 2.0)
            samples.add(.5f, false)
            samples.add(if (device == null) 1f else .51f, false)
            samples.add(0f, true)
            assertNull(samples.widths())
        }
        assertEquals(listOf(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 12f, 13f),
            penWidths.map { penLinePixels(it, true) })
        assertTrue(penWidths.all { penLinePixels(it, false) == 1f })
    }

    @Test fun pressureRespondsInBothDirectionsAndIgnoresReleaseZero() {
        samples.begin(1, 2.0)
        for (value in listOf(.2f, 1f, .3f)) samples.add(value, false)
        samples.add(0f, true)
        val widths = requireNotNull(samples.widths())
        assertTrue(widths[0] < widths[1] && widths[1] > widths[2])
        assertEquals(2.0, widths[1], 0.0)
        assertEquals(widths[2], widths[3], 0.0)
        samples.continueFromLastPoint()
        assertEquals(widths.takeLast(1), samples.widths())
        samples.begin(2, 2.0)
        samples.add(.5f, false)
        assertNull(samples.widths())
    }

    @Test fun straightPressurePeakSurvivesSimplificationDraftAndConversion() {
        val points = List(5) { MeasurePoint(it.toDouble(), 0.0) }
        val path = PenPath(points, listOf(.1, .2, .3, .2, .1)).simplify(.001)
        assertEquals(listOf(.1, .3, .1), path.widths)
        val strokes = listOf(PenStroke(1, path.points, 100, path.widths))
        val state = penState(strokes)
        val recovered = restorePen(state)
        assertEquals(strokes, recovered)
        assertEquals("PENWIDTHS 1.0 3.0 1.0", penWrites(binding, recovered).single().note.substringAfter('\n'))
        state.getJSONArray("strokes").getJSONObject(0).getJSONArray("widths").put(-1)
        assertTrue(runCatching { restorePen(state) }.isFailure)
    }

    @Test fun splitStrokeSharesPositionAndWidthAtSeam() {
        val points = List(510) { MeasurePoint(it.toDouble(), 0.0) }
        val widths = points.indices.map { (it + 1) * .001 }
        val writes = penWrites(binding, listOf(PenStroke(1, points, 120, widths)))
        assertEquals(2, writes.size)
        val parts = writes.map { it.note.substringAfter("PENWIDTHS ").split(' ').map(String::toDouble) }
        assertEquals(parts[0].last(), parts[1].first(), 0.0)
        assertEquals(widths.map { it * 10 }, parts[0] + parts[1].drop(1))
    }
}
