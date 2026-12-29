package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class UploadPacketsTest {
    @Test fun disjointGroupsKeepOriginalPainterBarriers() {
        val random = Random(442)
        val placements = List(2400) { i ->
            val x = if (i < 1100) i * 2f else random.nextInt(50).toFloat()
            val y = if (i < 1100) 0f else random.nextInt(50).toFloat()
            BlockPlacement(i % 7, ScenePackets.IDENTITY, RenderTile(0, 3, x, y, x + 1f, y + 1f))
        }
        val blocks = BlockMeshes(emptyList(), placements)
        val commands = placements.mapIndexed { i, p ->
            FillCommand(if (i > 1100 && i % 29 == 0) -1 else i, p.bounds)
        }
        val expected = mutableListOf<FillCommand>()
        val window = mutableListOf<FillCommand>()
        fun flush() {
            expected.addAll(window.groupBy { placements[it.instance].mesh }.values.flatten())
            window.clear()
        }
        for (c in commands) {
            if (c.instance < 0) {
                flush()
                expected.add(c)
            } else {
                val b = c.tile
                if (window.size == 512 || window.any { it.tile.intersects(b.minX, b.minY, b.maxX, b.maxY) })
                    flush()
                window.add(c)
            }
        }
        flush()
        assertEquals(expected, FillBatchOrder.reorder(commands, blocks))
    }

    @Test fun sharedPrefixAndSuffixMatchIndependentLevelQueries() {
        fun vertices(count: Int) = ByteBuffer.allocateDirect(12 * count).order(ByteOrder.nativeOrder())
        val bounds = RenderTile(0, 3, -1f, -1f, 1f, 1f)
        val placements = List(140) { BlockPlacement(0, ScenePackets.IDENTITY, bounds) }
        val line = bounds.copy(count = 2)
        val scene = RenderScene(
            vertices(6),
            listOf(listOf(line), emptyList(), listOf(line.copy(first = 2), line.copy(first = 4))),
            blocks = BlockMeshes(listOf(vertices(2)), placements, listOf(vertices(1800))),
            providedFills = placements.indices.map { FillCommand(it, bounds) },
        )
        val packets = ScenePackets(scene, setOf(100))
        for (view in listOf(
            FrameCoverage(-2f, -2f, 2f, 2f),
            FrameCoverage(1f, 1f, 3f, 3f),
            FrameCoverage(2f, 2f, 3f, 3f),
        )) {
            val upload = packets.uploadPackets(view)
            for (resolution in listOf(256f, 2048f, 8192f)) {
                val separate = packets.visible(view, resolution).asSequence().toList()
                assertEquals(separate, upload(resolution))
            }
        }
    }
}
