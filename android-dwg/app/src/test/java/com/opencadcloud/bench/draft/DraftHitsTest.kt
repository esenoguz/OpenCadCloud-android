package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class DraftHitsTest {
    private val t = DrawingTransform(200, 200, 1f)
    private fun line(id: Long, y: Double) = DraftEntry(id, DraftCommand(DraftTool.LINE,
        listOf(MeasurePoint(-1.0, y), MeasurePoint(1.0, y))))

    @Test fun tappingInsideAHandleAppendsFromTheLastPointWhileDraggingUsesANeighbor() {
        val a = MeasurePoint(0.0, 0.0)
        val b = MeasurePoint(1.0, 0.0)
        val c = MeasurePoint(2.0, 0.0)
        assertEquals(a, draftSnapAnchor(listOf(a), dragged = 0, appending = true))
        assertEquals(null, draftSnapAnchor(listOf(a), dragged = 0, appending = false))
        val path = listOf(a, b, c)
        assertEquals(c, draftSnapAnchor(path, dragged = 0, appending = true))
        assertEquals(b, draftSnapAnchor(path, dragged = 0, appending = false))
        assertEquals(b, draftSnapAnchor(path, dragged = 2, appending = false))
    }

    @Test fun selectionKeepsTiesAndDropsEarlierDistantCandidates() {
        val entries = List(20468) { line(it.toLong() + 20, 10.0 + it) } +
            listOf(line(9, .1), line(5, .02), line(4, .0), line(2, .0), line(1, -.03))
        assertEquals(listOf(4L, 2L, 5L), draftHits(entries, t, Offset(100f, 100f), 12f, 2f).map { it.handle })
        assertEquals(emptyList<DraftEntry>(), draftHits(entries, t, Offset(100f, 50f), 12f, 2f))
    }

    @Test fun closedEdgeAndDimensionExtensionsRemainSelectableAfterPanAndZoom() {
        val points = listOf(MeasurePoint(-.5, -.5), MeasurePoint(.5, -.5), MeasurePoint(.5, .5))
        val path = DraftCommand(DraftTool.POLYLINE, points, closed = true)
        val dim = DraftCommand(DraftTool.LINEAR, points.take(2), dimensionPoint = MeasurePoint(0.0, .5))
        val view = DrawingTransform(800, 400, 1.5f, .125f, -.25f)
        fun pick(p: MeasurePoint): List<Long> {
            val at = view.screen(p)
            return draftHits(listOf(DraftEntry(1, path), DraftEntry(2, dim), DraftEntry(3, path.copy(closed = false))),
                view, Offset(at.x.toFloat(), at.y.toFloat()), 3f, 1f).map { it.handle }
        }
        assertEquals(listOf(1L), pick(MeasurePoint(0.0, 0.0)))
        assertEquals(listOf(2L), pick(MeasurePoint(-.5, 0.0)))
        assertEquals(listOf(2L), pick(MeasurePoint(0.0, .5)))
    }

    @Test fun indexedPicksMatchFullScanAcrossHiddenLayersAndGroupBoundaries() {
        val points = listOf(MeasurePoint(-.5, -.5), MeasurePoint(.5, -.5), MeasurePoint(.5, .5))
        val path = DraftCommand(DraftTool.POLYLINE, points, closed = true)
        val dim = DraftCommand(DraftTool.LINEAR, points.take(2), dimensionPoint = MeasurePoint(0.0, .5))
        val rows = MutableList(129984) { line(it.toLong() + 100, it + 10.0) }
        rows[15] = DraftEntry(1, path, "a")
        rows[16] = line(2, 0.0).copy(layerId = "hidden")
        rows[255] = line(3, 0.0).copy(layerId = "b")
        rows[256] = line(4, 0.0).copy(layerId = "a")
        rows[rows.lastIndex] = DraftEntry(5, dim, "b")
        val index = IndexedDrafts(rows)
        var visited = 0
        index.visit(t, 88.0, 112.0, 88.0, 112.0) { visited++ }
        assertEquals(80, visited)
        val hidden = setOf("hidden")
        val visible = rows.filter { it.visibleOn(hidden) }
        val landscape = DrawingTransform(800, 400, 1.5f, .125f, -.25f)
        for (view in listOf(t, landscape, landscape.copy(rotation = 1.04), t.copy(rotation = -2.7))) {
            for (p in listOf(MeasurePoint(0.0, 0.0), MeasurePoint(-.5, 0.0), MeasurePoint(0.0, .5))) {
                val at = view.screen(p)
                val tap = Offset(at.x.toFloat(), at.y.toFloat())
                assertEquals(draftHits(visible, view, tap, 3f, 1f),
                    draftHits(index, view, tap, 3f, 1f, hidden))
            }
        }
        assertEquals(listOf(1L, 3L, 4L), draftHits(index, t, Offset(100f, 100f), 3f, 1f,
            hidden).map { it.handle })
    }
}
