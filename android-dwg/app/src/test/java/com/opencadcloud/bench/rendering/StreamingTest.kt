package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamingTest {
    @Test fun detailWindowIncludesWideStrokesAcrossEachEdge() {
        // At zoom 2 on this landscape display, one world unit is 500 pixels.
        val view = FrameCoverage.viewport(1000, 500, 2f, .25f, -.5f)
        val frame = FrameCoverage(-1.25f, -.25f, .75f, .75f)
        assertTrue(view.contains(FrameCoverage(frame.left - .012f, frame.bottom - .012f,
            frame.right + .012f, frame.top + .012f)))
        assertFalse(view.intersects(FrameCoverage(.766f, 0f, .77f, .1f)))
    }

    @get:Rule val temp = TemporaryFolder()
    private val mb = 1024L * 1024

    @Test fun indexedEditsFollowSmallScenesAndKeepFullReserve() {
        assertFalse(DecoderMemory.blockEdit(4 * mb, false))
        assertTrue(DecoderMemory.blockEdit(4 * mb + 1, false))
        assertTrue(DecoderMemory.blockEdit(75_697, true))
        assertFalse(DecoderMemory.blockEdit(63, true))
        assertFalse(DecoderMemory.blockEdit(128 * mb + 1, true))
        assertTrue(DecoderMemory.allowLargeEdit(2000 * mb, 64 * mb, false, 75_697, true))
        assertFalse(DecoderMemory.allowLargeEdit(2000 * mb, 64 * mb + 1, false, 75_697, true))
    }

    @Test fun largeEditsReserveDonorAndVerificationMemory() {
        assertTrue(DecoderMemory.allowLargeEdit(400 * mb, 64 * mb, false))
        assertFalse(DecoderMemory.allowLargeEdit(400 * mb, 64 * mb + 1, false))
        assertFalse(DecoderMemory.allowLargeEdit(400 * mb, 64 * mb, true))
        assertFalse(DecoderMemory.allowLargeEdit(400 * mb, 0, false))
    }

    @Test fun largeImportsRequireUnusedReaderMemory() {
        // At 320 MiB the existing reader allowance is 256 MiB.
        assertTrue(DecoderMemory.allowLargeImport(320, 64 * mb, false))
        assertFalse(DecoderMemory.allowLargeImport(320, 64 * mb + 1, false))
        assertFalse(DecoderMemory.allowLargeImport(320, 64 * mb, true))
        assertFalse(DecoderMemory.allowLargeImport(320, 0, false))
    }

    @Test fun fullAndPartialQueriesPreserveOrderBeforeAndAfterTreeBuild() {
        val boxes = List(500) {
            val x = ((it * 71) % 99).toFloat()
            val y = ((it * 11) % 41).toFloat()
            FrameCoverage(x, y, x + 1, y + 1)
        }
        val index = OrderedBoundsIndex(boxes)
        val full = FrameCoverage(0f, 0f, 100f, 42f)
        val edge = FrameCoverage(99f, 0f, 101f, 42f)
        for (view in listOf(full, full, edge, full, FrameCoverage(45f, 5f, 70f, 12f))) {
            assertEquals(boxes.indices.filter { view.intersects(boxes[it]) }, index.query(view))
        }
        assertTrue(OrderedBoundsIndex(emptyList()).query(full).isEmpty())
    }

    @Test fun budgetsRespectReserveAndDoNotGrowWithConsumption() {
        fun limit(available: Int, used: Int = 100, low: Boolean = false) =
            DecoderMemory.budgetMb(4000*mb, available*mb, 128*mb, 100*mb, used*mb, low)
        assertEquals(100, limit(400))
        assertEquals(700, limit(1512))
        assertEquals(2068, limit(2512, 600))
        assertEquals(1550, limit(2512))
        assertEquals(limit(2512), limit(2012, 600))
        assertEquals(2650, limit(3512))
        assertEquals(1000, limit(2512, low = true))
        assertEquals(0L, DecoderMemory.gpuBytes(4000*mb, 512*mb, 256*mb))
        assertEquals(128*mb, DecoderMemory.gpuBytes(4000*mb, 1024*mb, 384*mb))
        assertEquals(768*mb, DecoderMemory.gpuBytes(4000*mb, 3500*mb, 128*mb))
    }

    @Test fun invalidCacheIsIgnored() {
        val bytes = ByteArray(128) { it.toByte() }
        assertNull(PipelineStore.read(temp.root))
        PipelineStore.write(temp.root, bytes)
        assertArrayEquals(bytes, PipelineStore.read(temp.root))
        val file = temp.root.listFiles()!!.single()
        file.writeBytes(file.readBytes().also { it[10]++ })
        assertNull(PipelineStore.read(temp.root))
        file.writeBytes(ByteArray(23))
        assertNull(PipelineStore.read(temp.root))
    }

    @Test fun repeatedLabelsLeavePaletteSpaceForDistinctNeighbors() {
        val tile = RenderTile(0, 3, 0f, 0f, 1f, 1f)
        // Charging all 1024 copies at 16 bytes per vertex would exceed 16 MiB.
        val meshes = listOf(1200, 1500, 1500).map { ByteBuffer.allocateDirect(it * 12) }
        val placements = List(1026) { i ->
            BlockPlacement(maxOf(0, i - 1023), ScenePackets.IDENTITY, tile, 2)
        }
        val scene = RenderScene(
            ByteBuffer.allocateDirect(0),
            List(3) { emptyList() },
            blocks = BlockMeshes(emptyList(), placements, meshes),
            providedFills = placements.indices.map { FillCommand(it, tile) },
        )
        val packets = ScenePackets(scene)
        assertEquals(1024, packets.fills.sumOf { it.instances })
        assertEquals(2, packets.batchedCommands)
        assertEquals(3000 * 16, packets.batchBytes)
        assertEquals(3000, packets.fills.last().count)

        val separated = ScenePackets(scene, setOf(1025))
        assertEquals(0, separated.batchBytes)
        assertEquals(1025, separated.fills.last().fillOrderSegment)
    }

    @Test fun batchedFillsKeepEveryWordAndRespectPaletteBoundaries() {
        val tile = RenderTile(0,3,0f,0f,1f,1f)
        val meshes = List(67) { i ->
            ByteBuffer.allocateDirect(36 * (1 + i % 3)).order(ByteOrder.nativeOrder()).apply {
                repeat(limit() / 12) { k ->
                    putFloat(if (k == 0) -0f else i.toFloat())
                    putFloat(k.toFloat())
                    putInt(0xffaabb00.toInt() + i)
                }
                flip()
            }
        }
        val placements = meshes.indices.map { i ->
            BlockPlacement(i, floatArrayOf(1f,0f,0f,0f,1f,0f,i.toFloat(),0f,1f), tile, 2)
        }
        val scene = RenderScene(ByteBuffer.allocateDirect(0), List(3) { emptyList() },
            blocks = BlockMeshes(emptyList(), placements, meshes),
            providedFills = placements.indices.map { FillCommand(it, tile) })
        val packets = ScenePackets(scene).fills
        assertEquals(2, packets.size)
        var index = 0
        for (packet in packets) {
            var at = 0
            var slot = 0
            while (at < packet.data.limit()) {
                val mesh = meshes[index]
                assertEquals(index.toFloat(), packet.palette!![slot * 9 + 6], 0f)
                for (p in 0 until mesh.limit() step 12) {
                    for (word in 0..2) assertEquals(mesh.getInt(p+word*4),packet.data.getInt(at+word*4))
                    assertEquals(slot.toFloat(),packet.data.getFloat(at+12),0f)
                    at += 16
                }
                index++
                slot++
            }
        }
        assertEquals(meshes.size, index)
    }

    @Test fun sharedFillsRespectTouchingBoundsAndRasterBoundaries() {
        val meshes = List(2) { ByteBuffer.allocateDirect(1539 * 12).order(ByteOrder.nativeOrder()) }
        fun sceneAt(x: Float): RenderScene {
            val placements = listOf(0f, 2f, x).mapIndexed { i, left ->
                val tile = RenderTile(0, 1539, left, 0f, left + 1f, 1f)
                BlockPlacement(i % 2, floatArrayOf(1f,0f,0f,0f,1f,0f,left,0f,1f), tile, 2)
            }
            return RenderScene(
                ByteBuffer.allocateDirect(0), List(3) { emptyList() },
                blocks = BlockMeshes(emptyList(), placements, meshes),
                providedFills = placements.mapIndexed { i, p -> FillCommand(i, p.bounds) },
            )
        }
        val separate = sceneAt(4f)
        assertEquals(listOf(0,2,1), separate.renderFillCommands.map { it.instance })
        for (x in listOf(2.5f, 3f)) {
            val scene = sceneAt(x)
            assertEquals(scene.fillCommands, scene.renderFillCommands)
        }
        val source = separate.fillCommands.toMutableList()
        source.add(2, FillCommand(-1, source.first().tile))
        assertEquals(source, FillBatchOrder.reorder(source, separate.blocks))
        val packets = ScenePackets(separate, setOf(2))
            .visible(FrameCoverage(-10f,-10f,10f,10f),256f).asSequence().toList()
        assertEquals(listOf(0,0,2), packets.map { it.fillOrderSegment })
        for ((i,p) in packets.withIndex()) assertSame(meshes[i % 2], p.data)
    }

    @Test fun repeatedFillsShareGeometryWithoutCrossingPainterBarriers() {
        val mesh = ByteBuffer.allocateDirect(36).order(ByteOrder.nativeOrder())
        val tile = RenderTile(0,3,0f,0f,1f,1f)
        val placements = List(4) { i ->
            BlockPlacement(0, floatArrayOf(1f,0f,0f,0f,1f,0f,i.toFloat(),0f,1f), tile, 2)
        }
        val scene = RenderScene(
            ByteBuffer.allocateDirect(0), List(3) { emptyList() },
            blocks = BlockMeshes(emptyList(), placements, listOf(mesh)),
            providedFills = placements.indices.map { FillCommand(it, tile) },
        )
        val packets = ScenePackets(scene, setOf(2))
            .visible(FrameCoverage(-10f,-10f,10f,10f),256f).asSequence().toList()
        assertEquals(2, packets.size)
        assertEquals(listOf(0,2), packets.map { it.fillOrderSegment })
        for ((i, p) in packets.withIndex()) {
            assertSame(mesh, p.data)
            assertEquals(2, p.instances)
            assertEquals((2*i).toFloat(), p.transforms!!.getFloat(p.instanceOffset+16), 0f)
            assertEquals((2*i+1).toFloat(), p.transforms.getFloat(p.instanceOffset+40), 0f)
        }
    }

    @Test fun linePlacementsKeepPageOrderAndTighterVisibility() {
        val mesh = ByteBuffer.allocateDirect(32768 * 12).order(ByteOrder.nativeOrder())
        val placements = List(5) { i ->
            val x = i * 20f
            BlockPlacement(0, floatArrayOf(1f,0f,0f,0f,1f,0f,x,0f,1f), RenderTile(0,2,x,0f,x+1,1f))
        }
        val scene = RenderScene(ByteBuffer.allocateDirect(0), List(3) { emptyList() },
            blocks = BlockMeshes(listOf(mesh), placements))
        val all = FrameCoverage(-2f,-2f,100f,2f)
        fun packets(split: Boolean) = ScenePackets(scene, splitPlacements = split)
            .visible(all,256f).asSequence().toList()
        fun order(list: List<ScenePackets.Packet>) = list.flatMap { p ->
            (0 until p.instances).map { i ->
                Triple(p.first, p.count, p.transforms!!.getFloat(p.instanceOffset + i * 24 + 16))
            }
        }
        val old = packets(false)
        val tight = packets(true)
        assertEquals(4, old.size)
        assertEquals(10, tight.size)
        assertEquals(order(old), order(tight))
        val view = FrameCoverage(19f,-1f,22f,2f)
        assertEquals(listOf(Triple(0,32766,20f),Triple(32766,2,20f)),
            order(tight.filter { it.bounds.intersects(view) }))
    }

    @Test fun denseViewportSkipsOnlyAnOversizedDetailSet() {
        val vertices = java.io.RandomAccessFile(temp.newFile(), "rw").use { file ->
            file.setLength(48 * mb)
            file.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, file.length())
                .order(ByteOrder.nativeOrder())
        }
        val a = RenderTile(0, 1398100, -2f, -1f, 0f, 1f)
        val b = RenderTile(a.count, 1398102, 0f, -1f, 2f, 1f)
        val c = RenderTile(a.count + b.count, 2, 1f, -1f, 2f, 1f)
        val scene = RenderScene(vertices, listOf(listOf(a), listOf(b), listOf(a, b, c)))
        fun exceeds(left: Float, right: Float) =
            VulkanScene.exceedsDetailPool(scene, FrameCoverage(left, -1f, right, 1f))
        assertFalse(exceeds(-3f, -2.5f))
        assertFalse(exceeds(-1f, 0.9f))
        assertTrue(exceeds(0f, 1f))
        assertFalse(exceeds(0.1f, 2f))
    }

    @Test fun earlyPackingHonorsCancellationAndFreshBudget() {
        val vertices = java.io.RandomAccessFile(temp.newFile(), "rw").use { file ->
            file.setLength(144 * mb)
            file.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, file.length())
                .order(ByteOrder.nativeOrder())
        }
        val levels = List(3) { i -> listOf(RenderTile(i * 2, 2, -1f, -1f, 1f, 1f)) }
        val scene = RenderScene(vertices, levels)
        assertNull(VulkanScene.streamingMode(scene, 64 * mb))
        assertNull(VulkanScene.startPacking(scene, 64 * mb) { true })
        assertNull(VulkanScene.streamingMode(scene, 128 * mb, window = true))
        assertEquals(true, VulkanScene.streamingMode(scene, 128 * mb))
        assertEquals(false, VulkanScene.streamingMode(scene, 256 * mb))
        assertNull(VulkanScene.startPacking(scene, 128 * mb) { false }!!.join())
        var checks = 0
        assertNull(VulkanScene.startPacking(scene, 128 * mb) { ++checks < 2 }!!.join())
        assertTrue(checks >= 2)
        for (budget in listOf(128 * mb, 256 * mb)) {
            val early = VulkanScene.startPacking(scene, budget) { true }!!.join()!!
            val regular = VulkanScene(scene, streaming = budget == 128 * mb)
            assertSame(scene, early.scene)
            assertEquals(regular.streamId, early.streamId)
            assertEquals(regular.records, early.records)
            assertEquals(regular.models, early.models)
            assertArrayEquals(regular.sizes, early.sizes)
            for (i in regular.buffers.indices) {
                if (regular.buffers[i] === vertices) assertSame(vertices, early.buffers[i])
                else assertEquals(regular.buffers[i], early.buffers[i])
            }
        }
    }

    @Test fun drawRecordsPreserveOrderAcrossFullBatchAndTail() {
        val n = 343
        val data = ByteBuffer.allocateDirect(n * 3 * 2 * 12).order(ByteOrder.nativeOrder())
        val levels = List(3) { level ->
            // Reverse offsets keep adjacent draws from coalescing.
            List(n) { i -> RenderTile(2 * (level * n + n - 1 - i), 2, -1f, -0.5f, 0.25f, 1f) }
        }
        val buffer = VulkanScene(RenderScene(data, levels)).records
        assertEquals(0, buffer.position())
        assertEquals(3 * n * 64, buffer.remaining())
        repeat(3 * n) { i ->
            val at = i * 64
            assertEquals((i / n * n + n - 1 - i % n) * 2, buffer.getInt(at + 4))
            assertEquals(2, buffer.getInt(at + 8))
            assertEquals(12, buffer.getInt(at + 12))
            assertEquals(-0.5f, buffer.getFloat(at + 36), 0f)
            assertEquals(i / n, buffer.getInt(at + 48))
            assertEquals(0L, buffer.getLong(at + 56))
        }
    }

    @Test fun streamedAndStaticCommandsAddressIdenticalVertices() {
        val data = ByteBuffer.allocateDirect(144).order(ByteOrder.nativeOrder())
        repeat(36) { data.putInt(it*4, it+1) }
        val levels = List(3) { i ->
            listOf(RenderTile(i*2,2,-1f,-1f,0f,0f),RenderTile(i*2+6,2,0f,0f,1f,1f))
        }
        val scene = RenderScene(data, levels)
        data.position(12)
        val static = VulkanScene(scene)
        val streamed = VulkanScene(scene, streaming = true)
        assertEquals(12, data.position())
        assertEquals(144, data.limit())
        assertTrue(streamed.streamId >= 0)
        assertSame(data, streamed.buffers[streamed.streamId])
        assertEquals(static.records.limit(), streamed.records.limit())
        for (i in 0 until static.records.limit() step 64) {
            val record = streamed.records
            val id = record.getInt(i)
            assertEquals(record.getInt(i+48)==2, id==streamed.streamId)
            for (j in 8 until 64 step 4) assertEquals(static.records.getInt(i+j),record.getInt(i+j))
            val offset = record.getInt(i+4)*12
            val original = static.records.getInt(i+4)*12
            repeat(record.getInt(i+8)*12) { assertEquals(data.get(original+it),streamed.buffers[id].get(offset+it)) }
        }
    }
}
