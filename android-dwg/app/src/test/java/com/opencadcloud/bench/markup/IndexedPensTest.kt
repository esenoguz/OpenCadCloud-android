package com.opencadcloud.bench

import org.junit.Assert.assertEquals
import org.junit.Test

class IndexedPensTest {
    @Test fun cutsMatchFullScanAcrossBoundariesAndPartialLastPage() {
        val pens = List(259) { i ->
            val x = i.toDouble()
            val id = i + 1L
            val ink = PenStroke(1, listOf(MeasurePoint(x, -4.0), MeasurePoint(x, 4.0)),
                70, listOf(0.1, 0.4))
            val removal = if (i in 128..191 || i == 63) null
                else MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), "", 1, id)
            SavedPen(id, ink, removal)
        }
        val indexed = IndexedPens(pens)
        val edits = PenEdits(erased = setOf(65L))
        for (start in listOf(-100, 0, 60, 125, 188, 252)) {
            val path = listOf(MeasurePoint(start.toDouble(), 0.0), MeasurePoint(start + 10.0, 1.0))
            assertEquals(edits.erase(pens, path, 0.5), edits.erase(indexed, path, 0.5))
        }
    }
}
