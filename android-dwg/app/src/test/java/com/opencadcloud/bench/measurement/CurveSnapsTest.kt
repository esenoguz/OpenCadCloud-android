package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CurveSnapsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun projectedCoincidencesCannotInventAnElevation() {
        val line = doubleArrayOf(-1.0, 0.0, 1.0, 0.0, 0.0)
        val other = doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0)
        val center = MeasurePoint(0.0, 0.0)
        val options = SnapOptions(setOf(SnapMode.INTERSECTION))
        for (ambiguous in listOf(false, true)) {
            val data = ByteBuffer.allocate(if (ambiguous) 100 else 80)
            fun endpoint(x: Float, y: Float, z: Double) {
                data.putFloat(x).putFloat(y).putInt(0).putDouble(z)
            }
            if (ambiguous) endpoint(-1f, 0f, 9.0)
            endpoint(-1f, 0f, 1.0)
            endpoint(1f, 0f, 3.0)
            endpoint(0f, -1f, 2.0)
            endpoint(0f, 1f, 2.0)
            val index = SnapIndex(data, 20)
            val actual = index.crossing(center, .1, listOf(line, other), options)
            val along = index.nearestGeometry(MeasurePoint(.5, .01), .1, listOf(line))
            val end = index.nearest(MeasurePoint(-1.0, 0.0), .01)
            if (ambiguous) {
                assertNull(actual)
                assertNull(checkNotNull(along).z)
                assertNull(checkNotNull(end).z)
            } else {
                assertEquals(2.0, actual!!.z!!, 0.0)
                assertEquals(2.5, along!!.z!!, 0.0)
                assertEquals(1.0, end!!.z!!, 0.0)
            }
        }
    }
    private fun index(sweep: Double = 2*PI, a: Double = 1.0): SnapIndex {
        val file = temp.newFile()
        val data = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN)
        data.put("XYZ2".toByteArray()).putInt(0).putInt(1)
        for (value in listOf(0.0, 0.0, 123.0, a, 0.0, 0.0, 0.0, 1.0, 4.0, 0.0, sweep))
            data.putDouble(value)
        file.writeBytes(data.array())
        return SnapIndex.read(file)
    }

    @Test fun nonFiniteCurveCoordinatesAreRejected() {
        assertTrue(runCatching { index(a = Double.NaN) }.isFailure)
    }

    @Test fun sampledCurveJointsCannotOverrideAnalyticFeatures() {
        val snaps = index()
        val p = MeasurePoint(1.0, 0.0)
        val incoming = doubleArrayOf(.99, -.1, 1.0, 0.0, 2.0)
        val outgoing = doubleArrayOf(1.0, 0.0, .99, .1, 2.0)
        val transverse = doubleArrayOf(.9, -.05, 1.1, -.05, 2.0)
        val options = SnapOptions(setOf(SnapMode.APPARENT_INTERSECTION))
        for (pair in listOf(listOf(incoming, outgoing), listOf(outgoing, incoming))) {
            assertNull(snaps.crossing(p, .2, pair, options))
            assertNull(snaps.nearestGeometry(p, .2, pair))
        }
        val hit = snaps.crossing(p, .2, listOf(incoming, transverse), options)!!
        assertEquals(.995, hit.point.x, 1e-12)
        val line = outgoing.copyOf().also { it[4] = 0.0 }
        assertNotNull(snaps.crossing(p, .2, listOf(incoming, line), options))
    }

    @Test fun ellipseQuadrantPreservesAbsoluteZ() {
        val hit = index(a = 2.0).pick(MeasurePoint(.001, 1.0), .02, null,
            SnapOptions(setOf(SnapMode.QUADRANT)), null)!!
        assertEquals(3, hit.kind)
        assertEquals(127.0, hit.z!!, 1e-9)
    }

    @Test fun tangentRespectsArcLimits() {
        val arc = index(PI/2)
        val options = SnapOptions(setOf(SnapMode.TANGENT))
        val anchor = MeasurePoint(2.0, 0.0)
        val hit = arc.pick(MeasurePoint(.5,.87), .02, null, options, anchor)!!
        assertEquals(10, hit.kind)
        assertEquals(sqrt(.75), hit.point.y, 1e-12)
        assertNull(arc.pick(MeasurePoint(.5,-.87), .02, null, options, anchor))
    }

    @Test fun perpendicularUsesTheAnchorAndRespectsTheSweep() {
        val mode = SnapOptions(setOf(SnapMode.PERPENDICULAR))
        val anchor = MeasurePoint(3.0, 4.0)
        val arc = index(PI / 2)
        val pointer = MeasurePoint(.61, .79)
        val hit = arc.pick(pointer, .03, null, mode, anchor)!!
        assertEquals(8, hit.kind)
        assertEquals(.6, hit.point.x, 1e-12)
        assertEquals(.8, hit.point.y, 1e-12)
        assertEquals(126.2, hit.z!!, 1e-12)
        assertNull(arc.pick(MeasurePoint(-.6, -.8), .03, null, mode, anchor))
        assertNull(arc.pick(pointer, .03, null, mode, null))
        assertNull(arc.pick(pointer, .03, null, mode, MeasurePoint(0.0, 0.0)))
        assertNull(arc.pick(pointer, .03, null, mode, MeasurePoint(.6, .8)))
    }

    @Test fun ellipseNormalsIncludeInteriorFeetAndAnEccentricPartialArc() {
        val mode = SnapOptions(setOf(SnapMode.PERPENDICULAR))
        val ellipse = index(a = 2.0)
        val anchor = MeasurePoint(.75, 0.0)
        for (point in listOf(MeasurePoint(2.0, 0.0), MeasurePoint(-2.0, 0.0),
            MeasurePoint(1.0, sqrt(.75)), MeasurePoint(1.0, -sqrt(.75)))) {
            val hit = ellipse.pick(point, .001, null, mode, anchor)!!
            assertEquals(point.x, hit.point.x, 1e-10)
            assertEquals(point.y, hit.point.y, 1e-10)
        }
        val partial = index(PI/2, 500.0)
        val p = MeasurePoint(300.0, .8)
        val normal = MeasurePoint(p.x + .6/500, p.y + .8)
        val hit = partial.pick(p, .001, null, mode, normal)!!
        assertEquals(300.0, hit.point.x, 1e-9)
        assertEquals(.8, hit.point.y, 1e-10)
        assertEquals(126.2, hit.z!!, 1e-10)
    }

    @Test fun nearestLiesOnEllipse() {
        val hit = index(a = 2.0).pick(MeasurePoint(1.42,.71), .02, null,
            SnapOptions(setOf(SnapMode.NEAREST)), null)!!
        val p = hit.point
        assertEquals(1.0, p.x*p.x/4 + p.y*p.y, 1e-12)
    }

    @Test fun stackedCrossingsKeepXYWithoutChoosingAnArbitraryFloor() {
        val center = MeasurePoint(0.0, 0.0)
        val data = ByteBuffer.allocate(8 * 20)
        fun line(x: Double, y: Double, z: Double): DoubleArray {
            for (sign in listOf(-1, 1))
                data.putFloat((sign*x).toFloat()).putFloat((sign*y).toFloat()).putInt(0).putDouble(z)
            return doubleArrayOf(-x,-y,x,y,0.0)
        }
        val a = line(1.0,0.0,5.0)
        val b = line(0.0,1.0,5.0)
        val c = line(1.0,1.0,12.0)
        val d = line(1.0,-1.0,12.0)
        val index = SnapIndex(data,20)
        val both = SnapOptions(setOf(SnapMode.APPARENT_INTERSECTION, SnapMode.INTERSECTION))
        for (order in listOf(listOf(a,b,c,d), listOf(d,c,b,a), listOf(a,c,d,b))) {
            for (modes in listOf(both, SnapOptions(setOf(SnapMode.INTERSECTION)))) {
                val hit = requireNotNull(index.crossing(center, .1, order, modes))
                assertEquals(4, hit.kind)
                assertEquals(center, hit.coordinatePoint())
            }
        }
        val unique = requireNotNull(index.crossing(center, .1, listOf(c,a,b), both))
        assertEquals(4, unique.kind)
        assertEquals(5.0, unique.z!!, 0.0)
    }

    @Test fun onlyEqualInterpolatedElevationsCountAsRealCrossings() {
        val horizontal = doubleArrayOf(-1.0,0.0,1.0,0.0,0.0)
        val vertical = doubleArrayOf(0.0,-1.0,0.0,1.0,0.0)
        val point = MeasurePoint(0.0, 0.0)
        fun pick(z: Double, mode: SnapMode): SnapHit? {
            val data = ByteBuffer.allocate(80)
            fun endpoint(x: Float, y: Float, height: Double) {
                data.putFloat(x).putFloat(y).putInt(0).putDouble(height)
            }
            endpoint(-1f,0f,1.0)
            endpoint(1f,0f,3.0)
            endpoint(0f,-1f,z)
            endpoint(0f,1f,z)
            return SnapIndex(data,20).crossing(point,.1,listOf(horizontal,vertical),SnapOptions(setOf(mode)))
        }
        assertEquals(2.0, pick(2.0,SnapMode.INTERSECTION)!!.z!!, 0.0)
        assertNull(pick(4.0,SnapMode.INTERSECTION))
        assertNull(pick(4.0,SnapMode.APPARENT_INTERSECTION)!!.z)
    }
}
