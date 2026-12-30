package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class CoordinateTableTest {
    private val source = DraftBinding("drawing", "v1", "500000:4500000:100")
    private val table = CoordinateTable(source, MeasurePoint(-1.0, 1.0), .02,
        listOf(MeasurePoint(.125, -.5), MeasurePoint(-.25, .5)))

    @Test fun exportUsesDisplayedColumnsAndRetainsVisibleHeights() {
        val points = listOf(MeasurePoint(.0, .0), MeasurePoint(.1, .2, 0.0), MeasurePoint(.2, .3, -12.5))
        val frame = requireNotNull(source.frame.drawingFrame())
        val xy = coordinateRows(points, frame, table, false)
        val xyz = coordinateRows(points, frame, table, true)
        assertTrue(xy.all { it.size == 3 })
        assertEquals(xy, xyz.map { it.take(3) })
        assertEquals(listOf("—", "0.0000", "-12.5000"), xyz.map { it.last() })
        val text = CoordinateExport(xyz).text()
        assertEquals(points, CoordinateImport.parse(text, frame, 0).single().rows.map { it.point })
        assertTrue(CoordinateExport(xyz).ncn().endsWith(" -12.5000\r\n"))
        assertFalse(table.hasZ)
    }

    @Test fun labelsRemoveOnlyTheSignOfRoundedZero() {
        assertEquals("0.0000", xyValue(-0.0))
        assertEquals("0.0000", xyValue(-0.000000000001))
        assertEquals("-0.0001", xyValue(-0.00006))
    }

    @Test fun coordinatesAndInsertionUseDrawingUnits() {
        assertEquals("7 0 2.0 3 499900.0 4500100.0 500012.5 4499950.0 499975.0 4500050.0\n",
            table.payload(source))
        assertEquals("-12.3457", xyValue(-12.34567))
    }

    @Test fun coordinateHandlesIncludeBadgeAndNearbyTouchesAtAnyZoom() {
        for (zoom in listOf(1f, 10f)) {
            val t = DrawingTransform(1000, 800, zoom)
            val points = listOf(t.model(500f,400f), t.model(580f,400f))
            fun hit(x: Float, y: Float) = coordinateHandle(points,t,x,y,2f,false)
            assertEquals(0,hit(500f,400f))
            assertEquals(0,hit(500f,345f))
            assertEquals(0,hit(460f,420f))
            assertEquals(1,hit(555f,400f))
            assertEquals(0,hit(430f,400f))
            assertEquals(-1,hit(425f,400f))
            assertEquals(-1,coordinateHandle(points,t,460f,420f,2f,true))
        }
    }

    @Test fun reorderChangesWireSequenceWithoutChangingCoordinates() {
        val original = table.rows + MeasurePoint(.75, -1.0)
        val moved = original.moveCoordinate(0,2)
        assertEquals(listOf(original[1],original[2],original[0]),moved)
        assertEquals(original,moved.moveCoordinate(2,0))
        assertEquals(original,original.moveCoordinate(2,3))
        assertTrue(table.copy(rows=moved).payload(source).endsWith(" 499975.0 4500050.0 500075.0 4499900.0 500012.5 4499950.0\n"))
    }

    @Test fun edgeSpeedRampsInBothDirections() {
        assertEquals(0f, coordinateScroll(100f,200f,40f),0f)
        assertEquals(0f, coordinateScroll(40f,200f,40f),0f)
        assertEquals(-.5f, coordinateScroll(20f,200f,40f),.001f)
        assertEquals(.5f, coordinateScroll(180f,200f,40f),.001f)
        assertEquals(-1f, coordinateScroll(-10f,200f,40f),0f)
        assertEquals(1f, coordinateScroll(240f,200f,40f),0f)
    }

    @Test fun pointFlightHasSmoothEndpointsAndFixedMidpoint() {
        assertEquals(0.0, coordinateEase(0.0),0.0)
        assertEquals(0.5, coordinateEase(0.5),0.0)
        assertEquals(1.0, coordinateEase(1.0),0.0)
        assertTrue(coordinateEase(.25)<.25 && coordinateEase(.75)>.75)
        assertEquals(255,(0..254).map { coordinateInk(it) }.toSet().size)
    }

    @Test fun tableHitTestUsesDrawingFrameAndIgnoresOutsidePoints() {
        val item = coordinateCatalog("""[{"kind":7,"handle":"aF","points":[[500000,4500000],[500100,4500200]],"height":2}]""", source).single()
        assertEquals(175L,item.handle)
        assertEquals(MeasurePoint(1.0,2.0),item.rows.single())
        assertTrue(item.contains(item.center))
        assertFalse(item.contains(MeasurePoint(-1.0,0.0)))
    }

    @Test fun rejectInvalidOrStaleTable() {
        assertThrows(IllegalArgumentException::class.java) { table.payload(source.copy(revision="v2")) }
        for (rows in listOf(emptyList(), List(256){table.origin}, listOf(MeasurePoint(Double.NaN,0.0)))) {
            assertThrows(IllegalArgumentException::class.java) { table.copy(rows=rows).payload(source) }
        }
        assertTrue(table.copy(rows=List(255){table.origin}).payload(source).length < 32768)
    }
}
