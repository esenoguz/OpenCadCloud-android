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

    @Test fun denseCellRefinementPreservesHitsAndAmbiguousHeights() {
        val data = ByteBuffer.allocate(28 * 8200).order(ByteOrder.LITTLE_ENDIAN)
        fun add(x: Double, y: Double, z: Double) {
            data.putDouble(x).putDouble(y).putInt(0).putDouble(z)
        }
        // A distant point collapses every local feature into a single outer cell.
        add(1e8, 1e8, 0.0)
        repeat(8192) { i -> add(i % 128 + 1e-9, (i / 128).toDouble(), i.toDouble()) }
        add(1e-9, 0.0, -1.0)
        data.flip()
        val index = SnapIndex(data, 28)
        val queries = listOf(MeasurePoint(1e-9, 0.0), MeasurePoint(.5 + 1e-9, 30.0),
            MeasurePoint(1e8, 1e8), MeasurePoint(72.25, 63.0), MeasurePoint(80.0, 10.2))
        val before = queries.map { index.nearest(it, .6) }
        assertNotNull(before.first())
        assertNull(before.first()!!.z)
        index.refineDenseCells()
        assertEquals(before, queries.map { index.nearest(it, .6) })
        assertNull(index.nearest(MeasurePoint(5.4, 4.4), .2))
        assertEquals(320.0, index.crossing(MeasurePoint(64.0, 2.0), .1, listOf(
            doubleArrayOf(63.0, 2.0, 65.0, 2.0, 0.0),
            doubleArrayOf(64.0, 1.0, 64.0, 3.0, 0.0)), SnapOptions())!!.z!!, 1e-8)
    }

    @Test fun sharedCoordinateBitsAreExact() {
        val n = 97
        val raw = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        val packed = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        raw.put("XYZ7".toByteArray()).putInt(n).putInt(0)
        packed.put("XYZB".toByteArray()).putInt(n).putInt(0).putInt(1)
        val pages = (n + 31) / 32
        val payload = 16 + pages * 4
        packed.position(payload)
        val points = ArrayList<MeasurePoint>()
        repeat(pages) { g ->
            val a = listOf(0, 3, 8, 0)[g]
            val b = listOf(6, 1, 8, 0)[g]
            packed.putInt(16 + g * 4, ((a * 9 + b) shl 25) or ((packed.position() - payload) / 4))
            repeat(minOf(32, n - 32 * g)) { j ->
                val x = if (g == 0) -0.0 else Double.fromBits(g.toDouble().toRawBits() + j)
                val y = Double.fromBits((-4.0).toRawBits() + j)
                points.add(MeasurePoint(x, y))
                raw.putDouble(x).putDouble(y).putInt(8).putDouble(-0.0)
                fun suffix(v: Double, width: Int) {
                    repeat(if (j == 0) 8 else width) { packed.put((v.toRawBits() ushr (it * 8)).toByte()) }
                }
                suffix(x, a)
                suffix(y, b)
            }
            while (packed.position() % 4 != 0) packed.put(0)
        }
        packed.put(ByteArray((n + 3) and -4)).putInt(8).putDouble(-0.0)
        val grid = read(packed)
        val crc = java.util.zip.CRC32().apply { update(raw.array(), 0, raw.position()) }
        assertEquals(crc.value, grid.decodedSnapChecksum())
        for (i in listOf(0, 31, 32, 63, 64, 95, 96))
            assertEquals(points[i], requireNotNull(grid.nearest(points[i], 1e-16)).point)
        packed.putInt(16, -1)
        assertThrows(IllegalArgumentException::class.java) { read(packed) }
    }

    @Test fun indexedPointsPreserveXyzAndCurveBytes() {
        for (entries in listOf(3, 257)) {
            val n = 1027
            fun buf() = ByteBuffer.allocate(40000).order(ByteOrder.LITTLE_ENDIAN)
            val raw = buf().put("XYZ7".toByteArray()).putInt(n).putInt(1)
            val encoded = buf().put("XYZ9".toByteArray()).putInt(n).putInt(1).putInt(entries)
            fun xy(i: Int) = MeasurePoint(i + 1e-9, -i - 1e-9)
            fun z(i: Int) = if (i == 0) -0.0 else i + .125
            repeat(n) { i ->
                val p = xy(i)
                raw.putDouble(p.x).putDouble(p.y).putInt(8).putDouble(z(i % entries))
                encoded.putDouble(p.x).putDouble(p.y)
            }
            val ids = encoded.position()
            repeat(n) { i ->
                if (entries <= 256) encoded.put((i % entries).toByte())
                else encoded.putShort((i % entries).toShort())
            }
            while (encoded.position() % 4 != 0) encoded.put(0)
            repeat(entries) { encoded.putInt(8).putDouble(z(it)) }
            for (b in listOf(raw, encoded)) {
                for (v in doubleArrayOf(0.0, 0.0, 7.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 2 * Math.PI))
                    b.putDouble(v)
                b.putInt(0)
            }
            val grid = read(encoded)
            val checksum = java.util.zip.CRC32().apply { update(raw.array(), 0, raw.position()) }
            assertEquals(checksum.value, grid.decodedSnapChecksum())
            for (i in listOf(0, 256, n - 1)) {
                val hit = requireNotNull(grid.nearest(xy(i), 1e-10))
                assertEquals(xy(i), hit.point)
                assertEquals(z(i % entries).toRawBits(), requireNotNull(hit.z).toRawBits())
            }
            if (entries <= 256) encoded.put(ids, 3.toByte()) else encoded.putShort(ids, 257.toShort())
            assertThrows(IllegalArgumentException::class.java) { read(encoded) }
        }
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
