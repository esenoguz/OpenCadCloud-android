package com.opencadcloud.bench

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class CurveIntersectionTest {
    private val unit = SnapEllipse(
        0.0, 0.0, 8.0, 1.0, 0.0, 4.0, 0.0, 1.0, 3.0, 0.0, 2 * PI,
    )

    private fun SnapEllipse.cut(vararg xy: Double): List<DoubleArray> {
        val hits = mutableListOf<DoubleArray>()
        intersectLine(xy) { x, y, z, t -> hits.add(doubleArrayOf(x, y, z, t)) }
        return hits.sortedBy { it[3] }
    }

    private fun SnapEllipse.cross(other: SnapEllipse): List<DoubleArray> {
        val hits = mutableListOf<DoubleArray>()
        intersectCircle(other) { x, y, a, b -> hits.add(doubleArrayOf(x, y, a, b)) }
        return hits.sortedBy { it[1] }
    }

    @Test fun shearedEllipseReportsBothElevationsInSegmentOrder() {
        val ellipse = unit.copy(x = 1.0, y = 2.0, ax = 0.0, ay = 2.0, bx = -1.0, by = .5)
        assertFalse(ellipse.isCircle())
        val hits = ellipse.cut(1.0, 5.0, 1.0, -1.0, 0.0)
        assertEquals(2, hits.size)
        assertArrayEquals(doubleArrayOf(1.0, 4.0, 12.0, 1.0 / 6), hits[0], 1e-12)
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 4.0, 5.0 / 6), hits[1], 1e-12)
        val tangent = ellipse.cut(0.0, 0.0, 0.0, 5.0).single()
        assertArrayEquals(doubleArrayOf(0.0, 2.5, 11.0, .5), tangent, 1e-12)
        assertTrue(ellipse.cross(unit).isEmpty())
    }

    @Test fun lineSegmentAndWrappedClockwiseArcBothClipRoots() {
        val arc = unit.copy(start = PI / 4, sweep = -PI / 2)
        val atEnd = arc.cut(-2.0, 0.0, 1.0, 0.0).single()
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 12.0, 1.0), atEnd, 1e-12)
        assertTrue(arc.cut(-2.0, 0.0, .99, 0.0).isEmpty())
        assertTrue(arc.cut(0.0, -2.0, 0.0, 2.0).isEmpty())
        assertTrue(unit.cut(-2.0, 1.000001, 2.0, 1.000001).isEmpty())
        val tangent = unit.cut(-2.0, -1.0, 2.0, -1.0).single()
        assertArrayEquals(doubleArrayOf(0.0, -1.0, 5.0, .5), tangent, 1e-12)
    }

    @Test fun mirroredCircleUsesItsOwnArcAndZBasis() {
        val mirrored = unit.copy(
            x = 1.0, z = 12.0, ax = 0.0, ay = 1.0, az = 7.0,
            bx = 1.0, by = 0.0, bz = -2.0,
        )
        assertTrue(mirrored.isCircle())
        val h = sqrt(.75)
        val both = unit.cross(mirrored)
        assertEquals(2, both.size)
        assertArrayEquals(doubleArrayOf(.5, -h, 10 - 3 * h, 13 - 7 * h), both[0], 1e-12)
        assertArrayEquals(doubleArrayOf(.5, h, 10 + 3 * h, 13 + 7 * h), both[1], 1e-12)
        val arc = mirrored.copy(sweep = -PI / 2)
        assertArrayEquals(both[1], unit.cross(arc).single(), 1e-12)
        assertTrue(unit.copy(sweep = -PI).cross(arc).isEmpty())
        val reversed = arc.cross(unit).single()
        assertArrayEquals(doubleArrayOf(.5, h, 13 + 7 * h, 10 + 3 * h), reversed, 1e-12)
    }

    @Test fun tangentCirclesYieldOnePointAndDisjointOrCoincidentCirclesNone() {
        val touching = unit.cross(unit.copy(x = 2.0)).single()
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 12.0, 4.0), touching, 1e-12)
        val large = unit.copy(ax = 2.0, by = 2.0)
        val internal = unit.copy(x = 1.0).cross(large).single()
        assertArrayEquals(doubleArrayOf(2.0, 0.0, 12.0, 12.0), internal, 1e-12)
        assertTrue(unit.cross(unit).isEmpty())
        assertTrue(unit.cross(large).isEmpty())
        assertTrue(unit.cross(large.copy(x = .9)).isEmpty())
        assertTrue(unit.cross(unit.copy(x = 2.000001)).isEmpty())
    }

    @Test fun renderedSamplesStayWithinVisibleArcAndNormalizedTolerance() {
        val arc = unit.copy(start = 7 * PI / 4, sweep = PI / 2)
        assertTrue(arc.containsSample(1.0 + 1.9e-7, 0.0))
        assertFalse(arc.containsSample(1.0 + 2.1e-7, 0.0))
        assertFalse(arc.containsSample(-1.0, 0.0))
        assertFalse(arc.containsSample(.8, 0.0))
        val end = sqrt(.5).toFloat().toDouble()
        assertTrue(arc.containsSample(end, end))
        assertTrue(arc.containsSample(end, -end))
        val thin = unit.copy(x = .2, y = .7, by = .01)
        val x = (.2 + cos(.8)).toFloat().toDouble()
        val y = (.7 + .01 * sin(.8)).toFloat().toDouble()
        assertTrue(thin.containsSample(x, y))
        assertFalse(thin.containsSample(x, y + 1e-5))
    }

    @Test fun collapsedAndInvalidInputsNeverEmitHits() {
        for (curve in listOf(unit.copy(by = 0.0), unit.copy(z = Double.NaN), unit.copy(sweep = 0.0))) {
            assertFalse(curve.isCircle())
            assertFalse(curve.containsSample(1.0, 0.0))
            assertTrue(curve.cut(-2.0, 0.0, 2.0, 0.0).isEmpty())
            assertTrue(curve.cross(unit.copy(x = 1.0)).isEmpty())
        }
        assertTrue(unit.cut(1.0, 0.0, 1.0, 0.0).isEmpty())
        assertTrue(unit.cut(Double.NaN, 0.0, 1.0, 0.0).isEmpty())
    }
}
