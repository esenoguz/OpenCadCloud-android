package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GpuLayerSnapsTest {
    @get:Rule val temp = TemporaryFolder()

    private val layers = GpuLayers(intArrayOf(0xff1020, 0x122334), listOf(listOf("A"), listOf("B", "C")))
    private val origin = MeasurePoint(0.0, 0.0)
    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun xyz(points: Int, curves: Int = 0) =
        buffer(12 + points * 20 + curves * 92).put("XYZ3".toByteArray()).putInt(points).putInt(curves)
    private fun ByteBuffer.point(x: Float, y: Float, z: Double, material: Int, kind: Int = 0) {
        putFloat(x).putFloat(y).putInt(((material + 1) shl 3) or kind).putDouble(z)
    }
    private fun ByteBuffer.vertex(x: Float, y: Float, material: Int, alpha: Int = 0x46) {
        putFloat(x).putFloat(y)
        put((material ushr 16).toByte()).put((material ushr 8).toByte()).put(material.toByte()).put(alpha.toByte())
    }

    private fun scene(vertices: ByteBuffer = buffer(0), mesh: ByteBuffer? = null): RenderScene {
        val tile = RenderTile(0, vertices.limit() / 12, -1f, -1f, 1f, 1f)
        val blocks = if (mesh == null) BlockMeshes(emptyList(), emptyList()) else {
            val matrix = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, .25f, 0f, 1f)
            BlockMeshes(listOf(mesh), listOf(BlockPlacement(0, matrix, tile)))
        }
        return RenderScene(vertices, listOf(listOfNotNull(tile.takeIf { it.count > 0 })), blocks = blocks)
            .also { it.gpuLayers = layers }
    }

    @Test fun chordClassificationSurvivesLineWeightAndContrast() {
        for (weight in 0..24) for (contrast in 0..1) {
            val chord = 248 - weight * 8 + contrast
            val lines = buffer(48).apply {
                vertex(-1f, 0f, 0, chord)
                vertex(1f, 0f, 0, chord)
                vertex(-1f, .25f, 0, chord + 6)
                vertex(1f, .25f, 0, chord + 6)
            }
            val hits = SegmentSpatialIndex(scene(lines)).query(origin, .5)
            assertEquals(listOf(2.0, 0.0), hits.map { it[4] })
        }
    }

    @Test fun projectionRequiresVisibleConsistentUnambiguousFeatures() {
        val y = .175
        val display = y.toFloat()
        val scene = scene(buffer(24).apply { vertex(-1f, display, 0); vertex(1f, display, 0) })
        fun projection(midpoint: Double, duplicate: Boolean): Double {
            // Nearby unrelated endpoints share the first endpoint's grid cell.
            val neighbors = 256
            val count = neighbors + if (duplicate) 4 else 3
            val file = temp.newFile()
            file.writeBytes(buffer(12 + count * 36).apply {
                put("XYZ5".toByteArray()).putInt(count).putInt(0)
                point(-1f, display, 0.0, 0)
                point(1f, display, 0.0, 0)
                point(0f, midpoint.toFloat(), 0.0, 0, 1)
                if (duplicate) point(-1f, display, 0.0, 1)
                repeat(neighbors) { point((-1.0 + (it + 1) * .00001).toFloat(), display, 0.0, 0) }
                putDouble(-1.0).putDouble(y)
                putDouble(1.0).putDouble(y)
                putDouble(0.0).putDouble(midpoint)
                if (duplicate) putDouble(-1.0).putDouble(y + 1e-10)
                repeat(neighbors) { putDouble(-1.0 + (it + 1) * .00001).putDouble(y) }
            }.array())
            val index = SnapIndex.read(file).also { it.geometry = scene }
            return requireNotNull(index.nearestGeometry(MeasurePoint(.21, y + .001), .01)).point.y
        }
        assertEquals(y, projection(y, false), 0.0)
        assertEquals(display.toDouble(), projection(y + 1e-10, false), 0.0)
        assertEquals(display.toDouble(), projection(y, true), 0.0)
        layers.update(setOf("C"))
        assertEquals(y, projection(y, true), 0.0)
    }

    @Test fun toggleInvalidatesHeldHitsAndExcludesHiddenZEvenAfterTreeReload() {
        val file = temp.newFile()
        file.writeBytes(xyz(4).apply {
            point(-1f, 0f, 10.0, 0)
            point(-1f, 0f, 99.0, 1)
            point(1f, 0f, 20.0, 0)
            point(0f, 1f, 123.0, -1, 7)
        }.array())
        val scene = scene(buffer(24).apply { vertex(-1f, 0f, 0); vertex(1f, 0f, 0) })
        val first = SnapIndex.read(file).also { it.geometry = scene }
        val start = MeasurePoint(-1.0, 0.0)
        assertNull(requireNotNull(first.nearest(start, .01)).z)
        val out = ByteArrayOutputStream()
        assertTrue(first.writeTree(DataOutputStream(out)))
        val tree = ByteBuffer.wrap(out.toByteArray())
        val index = SnapIndex.read(file, tree)
        assertTrue(index.attach(scene, tree))
        layers.update(setOf("C"))
        assertEquals(10.0, index.nearest(start, .01)?.z)
        assertEquals(15.0, index.nearestGeometry(origin, .01)?.z)
        val end = MeasurePoint(1.0, 0.0)
        val held = requireNotNull(index.nearest(end, .01))
        assertEquals(0, held.kind)
        layers.update(setOf("A", "C"))
        assertNull(index.pick(end, .01, held, SnapOptions(), null))
        assertNull(index.preferred(end, .01, held))
        assertNull(index.nearestGeometry(origin, .01))
        val nodes = SnapOptions(setOf(SnapMode.NODE))
        assertEquals(123.0, index.nearest(MeasurePoint(0.0, 1.0), .01, nodes)?.z)
        layers.update(emptySet())
        assertEquals(20.0, index.nearest(end, .01)?.z)
    }

    @Test fun curveTableFiltersQuadrantsTangentsAndProjectionsAfterPointRecords() {
        val file = temp.newFile()
        file.writeBytes(xyz(1, 2).apply {
            point(-2f, -2f, 0.0, 0)
            for (x in listOf(0.0, 5.0)) {
                for (v in listOf(x, 0.0, 10.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 2 * PI)) putDouble(v)
            }
            putInt(1).putInt(2)
        }.array())
        val index = SnapIndex.read(file).also { it.geometry = scene() }
        val quadrants = SnapOptions(setOf(SnapMode.QUADRANT))
        val point = MeasurePoint(1.0, 0.0)
        val held = requireNotNull(index.pick(point, .01, null, quadrants, null))
        fun tangent() = index.pick(MeasurePoint(.5, .866), .01, null,
            SnapOptions(setOf(SnapMode.TANGENT)), MeasurePoint(2.0, 0.0))
        fun projection() = index.pick(point, .01, null, SnapOptions(setOf(SnapMode.NEAREST)), null)
        assertEquals(10, tangent()?.kind)
        assertEquals(5, projection()?.kind)
        layers.update(setOf("A"))
        assertNull(index.pick(point, .01, held, quadrants, null))
        assertNull(tangent())
        assertNull(projection())
        assertEquals(3, index.pick(MeasurePoint(6.0, 0.0), .01, null, quadrants, null)?.kind)
    }

    @Test fun analyticLineAndCircleCrossingObeysBothLayerScopes() {
        val file = temp.newFile()
        file.writeBytes(xyz(2, 1).apply {
            point(-1f, .25f, 7.0, 0)
            point(1f, .25f, 7.0, 0)
            for (v in listOf(0.0, 0.0, 7.0, .5, 0.0, 0.0, 0.0, .5, 0.0, 0.0, 2 * PI)) putDouble(v)
            putInt(2)
        }.array())
        val line = buffer(24).apply { vertex(-1f, .25f, 0); vertex(1f, .25f, 0) }
        val index = SnapIndex.read(file).also { it.geometry = scene(line) }
        val options = SnapOptions(setOf(SnapMode.INTERSECTION))
        fun pick() = index.pick(MeasurePoint(.43, .25), .01, null, options, null)
        val hit = requireNotNull(pick())
        assertEquals(kotlin.math.sqrt(3.0) / 4, hit.point.x, 1e-12)
        assertEquals(7.0, hit.z)
        for (layer in listOf("A", "B", "C")) {
            layers.update(setOf(layer))
            assertNull(pick())
        }
        layers.update(emptySet())
        assertEquals(hit.point, pick()?.point)
    }

    @Test fun hiddenSegmentsCannotFillCandidateHeapOrIntersectAnInstancedBlock() {
        val lines = buffer(128 * 24).apply {
            repeat(128) { vertex(-1f, 0f, 0); vertex(1f, 0f, 0) }
        }
        val mesh = buffer(24).apply { vertex(-.24f, -1f, 1); vertex(-.24f, 1f, 1) }
        val index = SnapIndex(buffer(0)).also { it.geometry = scene(lines, mesh) }
        val crossing = SnapOptions(setOf(SnapMode.APPARENT_INTERSECTION))
        fun pick() = index.pick(origin, .02, null, crossing, null)
        assertEquals(11, pick()?.kind)
        layers.update(setOf("A"))
        assertNull(pick())
        assertEquals(.01, requireNotNull(index.nearestGeometry(origin, .02)).point.x, 1e-7)
        layers.update(setOf("C"))
        assertNull(pick())
        assertEquals(origin, index.nearestGeometry(origin, .02)?.point)
        layers.update(emptySet())
        assertEquals(11, pick()?.kind)
    }

    @Test fun rgbOrderAndUnsignedMaterialBytesAreIndependentOfLineFlags() {
        val id = 0x180
        val palette = GpuLayers(IntArray(id + 1), List(id + 1) { listOf(it.toString()) })
        val line = buffer(24).apply { vertex(-1f, 0f, id); vertex(1f, 0f, id) }
        val scene = scene(line).also { it.gpuLayers = palette }
        val index = SnapIndex(buffer(0)).also { it.geometry = scene }
        palette.update(setOf("128"))
        assertNotNull(index.nearestGeometry(origin, .01))
        palette.update(setOf(id.toString()))
        assertNull(index.nearestGeometry(origin, .01))
    }
}
