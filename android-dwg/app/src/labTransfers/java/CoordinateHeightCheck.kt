package com.opencadcloud.bench

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI

internal fun checkCoordinateHeight(context: Context) {
    val file = File.createTempFile("coordinate-height", ".bin", context.cacheDir)
    try {
        val layers = GpuLayers(intArrayOf(1, 2, 3), listOf(listOf("A"), listOf("B"), listOf("L")))
        val xyz = ByteBuffer.allocate(12 + 3 * 20 + 2 * 92).order(ByteOrder.LITTLE_ENDIAN)
        xyz.put("XYZ3".toByteArray()).putInt(3).putInt(2)
        val vertices = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        for (y in listOf(-.5f, .5f)) {
            xyz.putFloat(.5f).putFloat(y).putInt(3 shl 3).putDouble(7.0)
            vertices.putFloat(.5f).putFloat(y).put(0).put(0).put(2).put(0x46)
        }
        xyz.putFloat(.5f).putFloat(0f).putInt(1 shl 3).putDouble(99.0)
        for (z in listOf(1.0, 5.0)) {
            for (v in listOf(0.0, 0.0, z, .5, 0.0, 0.0, 0.0, .5, 0.0, 0.0, 2 * PI)) xyz.putDouble(v)
        }
        file.writeBytes(xyz.putInt(1).putInt(2).array())
        val index = SnapIndex.read(file)
        index.geometry = RenderScene(vertices, listOf(listOf(RenderTile(0, 2, -1f, -1f, 1f, 1f)))).also {
            it.gpuLayers = layers
        }
        val point = MeasurePoint(.5, 0.0)
        fun expect(mode: SnapMode, z: Double?) {
            val hit = requireNotNull(index.pick(point, .02, null, SnapOptions(setOf(mode)), MeasurePoint(.75, 0.0)))
            check(hit.coincides(.5, 0.0) && hit.coordinatePoint().z == z) { "$mode expected $z, got $hit" }
        }
        check(index.nearest(point, 1e-9, SnapOptions())?.z == 99.0)
        layers.update(setOf("L"))
        expect(SnapMode.QUADRANT, null)
        for (mode in listOf(SnapMode.NEAREST, SnapMode.PERPENDICULAR)) {
            layers.update(setOf("L"))
            expect(mode, null)
            layers.update(setOf("B"))
            expect(mode, null)
            layers.update(setOf("B", "L"))
            expect(mode, 1.0)
            layers.update(setOf("A", "B"))
            expect(mode, 7.0)
            if (mode == SnapMode.PERPENDICULAR) {
                val path = listOf(MeasurePoint(.1, .3), MeasurePoint(.2, .1))
                val anchor = path.measurementAnchor(true, -1, false)
                val foot = requireNotNull(index.pick(MeasurePoint(.5, .11), .02, null, SnapOptions(setOf(mode)), anchor))
                check(foot.coincides(.5, .1) && foot.coordinatePoint().z == 7.0)
                val triangle = path + foot.point
                check(triangle.measurementAnchor(true, 2, true) == path.last())
                check(triangle.measurementAnchor(true, 0, true) == foot.point)
                check(triangle.measurementAnchor(true, 0, false) == path.last())
            }
        }
        // The left end lies on two levels. The right end meets another line at Z=7.
        val heights = ByteBuffer.allocate(5 * 20).order(ByteOrder.LITTLE_ENDIAN)
        val lines = ByteBuffer.allocate(4 * 12).order(ByteOrder.LITTLE_ENDIAN)
        fun vertex(x: Float, y: Float, z: Double) {
            heights.putFloat(x).putFloat(y).putInt(0).putDouble(z)
            lines.putFloat(x).putFloat(y).putInt(0)
        }
        vertex(-1f, 0f, 1.0)
        vertex(1f, 0f, 7.0)
        vertex(1f, -1f, 7.0)
        vertex(1f, 1f, 7.0)
        heights.putFloat(-1f).putFloat(0f).putInt(0).putDouble(9.0)
        val tee = SnapIndex(heights, 20)
        tee.geometry = RenderScene(lines, listOf(listOf(RenderTile(0, 4, -1f, -1f, 1f, 1f))))
        for (mode in listOf(SnapMode.INTERSECTION, SnapMode.NEAREST, SnapMode.PERPENDICULAR)) {
            val anchor = if (mode == SnapMode.PERPENDICULAR) MeasurePoint(1.0, .5) else null
            val pick = checkNotNull(tee.pick(MeasurePoint(1.0, 0.0), .01, null, SnapOptions(setOf(mode)), anchor))
            check(pick.coordinatePoint() == MeasurePoint(1.0, 0.0, 7.0)) { "$mode lost endpoint Z: $pick" }
        }
        val nearest = SnapOptions(setOf(SnapMode.NEAREST))
        for (x in listOf(-1.0, 0.0)) {
            val hit = checkNotNull(tee.pick(MeasurePoint(x, .001), .01, null, nearest, null))
            check(hit.coordinatePoint().z == null)
        }
        // Two floors share a projected crossing. Resolve height only after the
        // other floor is hidden, using the same segment and layer filters as picking.
        val floors = GpuLayers(intArrayOf(1, 2), listOf(listOf("LOW"), listOf("HIGH")))
        val stacked = ByteBuffer.allocate(12 + 8 * 20).order(ByteOrder.LITTLE_ENDIAN)
        stacked.put("XYZ3".toByteArray()).putInt(8).putInt(0)
        val edges = ByteBuffer.allocate(8 * 12).order(ByteOrder.LITTLE_ENDIAN)
        fun edge(x: Float, y: Float, material: Int, z: Double) {
            for (sign in listOf(-1, 1)) {
                stacked.putFloat(sign*x).putFloat(sign*y).putInt((material+1) shl 3).putDouble(z)
                edges.putFloat(sign*x).putFloat(sign*y).put(0).put(0).put(material.toByte()).put(0x46)
            }
        }
        edge(1f, 0f, 0, 5.0)
        edge(1f, 1f, 1, 12.0)
        edge(0f, 1f, 0, 5.0)
        edge(1f, -1f, 1, 12.0)
        val floorFile = File.createTempFile("stacked-xy", ".bin", context.cacheDir)
        val floorIndex = try {
            floorFile.writeBytes(stacked.array())
            SnapIndex.read(floorFile)
        } finally { floorFile.delete() }
        floorIndex.geometry = RenderScene(edges, listOf(listOf(RenderTile(0, 8, -1f, -1f, 1f, 1f)))).also {
            it.gpuLayers = floors
        }
        val modes = SnapOptions(setOf(SnapMode.INTERSECTION, SnapMode.APPARENT_INTERSECTION))
        var held: SnapHit? = null
        fun checkFloor(hidden: Set<String>, expected: Double?) {
            floors.update(hidden)
            val picked = checkNotNull(floorIndex.pick(MeasurePoint(.001, -.001), .02, held, modes, null))
            check(picked.kind == 4 && picked.coincides(0.0, 0.0) && picked.coordinatePoint().z == expected) {
                "Hidden $hidden expected $expected, got $picked"
            }
            held = picked
        }
        checkFloor(emptySet(), null)
        checkFloor(setOf("HIGH"), 5.0)
        checkFloor(setOf("LOW"), 12.0)
        checkFloor(emptySet(), null)
    } finally {
        file.delete()
    }
}
