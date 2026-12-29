package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PointMarkerPacketTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlySimpleMarkerMeshesCanShareTheInactiveTabBudget() {
        val points = scene(hidden = true)
        assertEquals(points.vertices.limit() + 24L + 32L, InactiveTab.incomingBytes(points))
        assertNull(InactiveTab.incomingBytes(scene(hidden = false)))
    }

    /** Encode the same CGB2 vertex and placement layout as writeBlockInstances. */
    private fun scene(hidden: Boolean): RenderScene {
        val bytes = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        val meshCount = if (hidden) 1 else 2
        bytes.putInt(0x43474232).putInt(meshCount).putInt(if (hidden) 1 else 3)
        fun mesh(x: Float, y: Float, u: Float, v: Float) {
            bytes.putInt(2)
            bytes.putFloat(x).putFloat(y).putInt(0xfd0000ff.toInt())
            bytes.putFloat(u).putFloat(v).putInt(0xfd0000ff.toInt())
            bytes.putInt(0)
        }
        mesh(.25f, -.5f, .25f, -.5f)
        if (!hidden) mesh(-1f, -1f, 1f, 1f)
        fun stroke(x: Float, y: Float, u: Float, v: Float) {
            bytes.putInt(0).putInt(4)
            bytes.putFloat(x).putFloat(y).putFloat(u).putFloat(v).putFloat(0f).putFloat(0f)
            bytes.putFloat(.25f).putFloat(-.5f).putFloat(.25f).putFloat(-.5f)
        }
        if (hidden) {
            stroke(0f, 0f, 0f, 0f)
        } else {
            stroke(-.1f, 0f, .1f, 0f)
            stroke(0f, -.1f, 0f, .1f)
            bytes.putInt(1).putInt(1)
            bytes.putFloat(1f).putFloat(0f).putFloat(0f).putFloat(1f).putFloat(0f).putFloat(0f)
            bytes.putFloat(-1f).putFloat(-1f).putFloat(1f).putFloat(1f)
        }
        val file = temp.newFile()
        file.writeBytes(bytes.array().copyOf(bytes.position()))
        val blocks = BlockMeshes.read(file)
        return RenderScene(ByteBuffer.allocateDirect(0), List(3) { emptyList() }, blocks = blocks)
    }

    @Test
    fun markerOffsetsAreSeparateFromRegularBlockTransformsAtEveryDetailLevel() {
        val scene = scene(hidden = false)
        assertEquals(FrameCoverage(-1f, -1f, 1f, 1f), FrameCoverage.scene(scene))
        val gpu = VulkanScene(scene)
        assertEquals(3 * 2 * 64, gpu.records.remaining())
        repeat(3) { level ->
            val marker = level * 2 * 64
            assertEquals(2, gpu.records.getInt(marker + 28))
            val offset = gpu.records.getInt(marker + 20) * 32
            assertEquals(1f, gpu.models.getFloat(offset + 24), 0f)
            assertEquals(-.1f, gpu.models.getFloat(offset), 0f)
            assertEquals(.1f, gpu.models.getFloat(offset + 8), 0f)
            assertEquals(-.1f, gpu.models.getFloat(offset + 32 + 4), 0f)
            assertEquals(.1f, gpu.models.getFloat(offset + 32 + 12), 0f)
            val block = gpu.records.getInt(marker + 64 + 20) * 32
            assertEquals(0f, gpu.models.getFloat(block + 24), 0f)
            assertEquals(1f, gpu.models.getFloat(block), 0f)
        }
    }

    @Test
    fun onlyHiddenPointKeepsAnExactModelCenterAndAnInvisibleStroke() {
        val scene = scene(hidden = true)
        assertEquals(FrameCoverage(.25f, -.5f, .25f, -.5f), FrameCoverage.scene(scene))
        val gpu = VulkanScene(scene)
        assertEquals(3 * 64, gpu.records.remaining())
        repeat(4) { assertEquals(0f, gpu.models.getFloat(it * 4), 0f) }
        assertEquals(1f, gpu.models.getFloat(24), 0f)
        assertTrue(scene.blocks.placements.all { it.flags and 1 == 0 })
    }
}
