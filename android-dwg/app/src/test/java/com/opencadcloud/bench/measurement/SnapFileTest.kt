package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnapFileTest {
    @get:Rule val temp = TemporaryFolder()

    private val position = MeasurePoint(1.5, -3.0)
    private val nodes = SnapOptions(setOf(SnapMode.NODE))

    private fun read(bytes: ByteBuffer): SnapIndex {
        val file = temp.newFile()
        file.writeBytes(bytes.array().copyOf(bytes.position()))
        return SnapIndex.read(file)
    }

    @Test fun inlineDoublePointsAndTrailingCurveRetainCoordinatesAndHeight() {
        for (version in 6..7) {
            val n = 32769
            val bytes = ByteBuffer.allocate(12 + n * 28 + 92).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("XYZ$version".toByteArray()).putInt(n).putInt(1)
            fun point(i: Int) = MeasurePoint(i % 256 - 128 + 1e-8, i / 256 - 64 - 1e-8)
            repeat(n) { i ->
                val p = point(i)
                bytes.putDouble(p.x).putDouble(p.y).putInt(if (version == 7) 8 else 0).putDouble(i + .125)
            }
            // One unit circle after an odd number of unaligned point records.
            for (v in doubleArrayOf(0.0, 0.0, 7.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 2 * Math.PI))
                bytes.putDouble(v)
            if (version == 7) bytes.putInt(0)
            val grid = read(bytes)
            for (i in intArrayOf(0, 1, 255, 256, 16384, n - 1)) {
                val hit = requireNotNull(grid.nearest(point(i), 1e-10))
                assertEquals(point(i), hit.point)
                assertEquals(i + .125, requireNotNull(hit.z), 0.0)
            }
            val hit = requireNotNull(grid.pick(MeasurePoint(.001, 1.001), .01, null,
                SnapOptions(setOf(SnapMode.QUADRANT)), null))
            assertEquals(0.0, hit.point.x, 1e-9)
            assertEquals(1.0, hit.point.y, 1e-9)
            assertEquals(7.0, requireNotNull(hit.z), 0.0)
        }
    }

    @Test fun sharedCornerUsesOriginalXYUnlessAmbiguous() {
        val x = .175f.toDouble()
        val y = -.325f.toDouble()
        for (n in 1..2) {
            val bytes = ByteBuffer.allocate(12 + n * 36).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("XYZ5".toByteArray()).putInt(n).putInt(0)
            repeat(n) { bytes.putFloat(x.toFloat()).putFloat(y.toFloat()).putInt(0).putDouble(0.0) }
            repeat(n) { bytes.putDouble(.175 + it * 1e-10).putDouble(-.325) }
            val lines = listOf(doubleArrayOf(x,y,x,1.0,0.0), doubleArrayOf(x,y,1.0,y,0.0))
            val hit = requireNotNull(read(bytes).crossing(MeasurePoint(x,y), .01, lines, null))
            assertEquals(if (n == 1) MeasurePoint(.175,-.325) else MeasurePoint(x,y), hit.point)
        }
    }

    @Test fun preciseNodeOnFloatGridBoundaryIsSelectable() {
        val bytes = ByteBuffer.allocate(12 + 3 * 36).order(ByteOrder.LITTLE_ENDIAN)
        val x = .5 - 1e-9
        val values = listOf(0.0, x, 1.0)
        bytes.put("XYZ5".toByteArray()).putInt(3).putInt(0)
        for (v in values) bytes.putFloat(v.toFloat()).putFloat(v.toFloat()).putInt(7).putDouble(2.0)
        for (v in values) bytes.putDouble(v).putDouble(v)
        val index = read(bytes)
        val p = MeasurePoint(x, x)
        assertEquals(p, index.nearest(p, 1e-10, nodes)?.point)
        assertNull(index.nearest(MeasurePoint(.5, .5), 1e-10, nodes))
    }

    @Test fun equalDistanceNodesDoNotShareAmbiguityAcrossLocations() {
        fun choose(vararg heights: Pair<Float, Double>): SnapHit {
            val bytes = ByteBuffer.allocate(4 + heights.size * 20).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("XYZ1".toByteArray())
            for ((x, z) in heights) bytes.putFloat(x).putFloat(0f).putInt(7).putDouble(z)
            return requireNotNull(read(bytes).nearest(MeasurePoint(0.0, 0.0), 2.0, nodes))
        }
        val winner = choose(-1f to 5.0, -1f to 12.0, 1f to 8.0)
        assertEquals(MeasurePoint(1.0, 0.0, 8.0), winner.coordinatePoint())
        assertNull(choose(1f to 5.0, -1f to 8.0, 1f to 12.0).z)
    }

    @Test fun exactPlanPositionsSurviveDisplayQuantization() {
        for (version in 4..5) {
            val bytes = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            bytes.put("XYZ$version".toByteArray()).putInt(1).putInt(0)
            bytes.putFloat(-.75f).putFloat(.175f).putInt(7).putDouble(0.0)
            bytes.putDouble(-.75).putDouble(.175)
            val p = requireNotNull(read(bytes).nearest(MeasurePoint(-.75, .175), .01, nodes)).point
            assertEquals(320.0, 250.0 + p.y * 400.0, 0.0)
        }
    }

    @Test fun nodeSelectionPreservesHeightAcrossDiskFormats() {
        for (version in 0..3) {
            val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            if (version > 0) bytes.put("XYZ$version".toByteArray(Charsets.US_ASCII))
            if (version >= 2) bytes.putInt(1).putInt(0)
            bytes.putFloat(1.5f).putFloat(-3f).putInt(7)
            if (version > 0) bytes.putDouble(37.125)
            val index = read(bytes)
            assertNull(index.nearest(position, 0.01))
            val hit = requireNotNull(index.nearest(position, 0.01, nodes))
            assertEquals(position, hit.point)
            assertEquals(7, hit.kind)
            assertEquals(if (version == 0) null else 37.125, hit.z)
        }
    }

    @Test fun truncatedCurveTableIsNeverTreatedAsLegacyPoints() {
        val bytes = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("XYZ2".toByteArray(Charsets.US_ASCII)).putInt(0).putInt(1)
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }
    }

    @Test fun xyz3RequiresMaterialForEveryCurve() {
        val bytes = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("XYZ3".toByteArray()).putInt(0).putInt(1).put(ByteArray(88))
        assertThrows(IllegalArgumentException::class.java) { read(bytes) }
    }
}
