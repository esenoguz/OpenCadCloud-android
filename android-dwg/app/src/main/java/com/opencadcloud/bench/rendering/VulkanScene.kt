package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

/**
 * Immutable scene bridge: source bytes, shared meshes, transforms and painter order stay
 * authoritative.
 */
internal class VulkanScene(
    val scene: RenderScene,
    // Explicit Vulkan-only development input: one boundary per image for each
    // resolved detail level. Null keeps the legacy background-image contract.
    // Non-null selects straight RGBA8 source-over blending for all images;
    // callers must not supply premultiplied pixel payloads through this path.
    imageBoundaries: List<List<Int>>? = null,
    // Alternative: indices in source fillCommands, before fill reordering,
    // instancing and merging. Currently inserts among fills only, not lines.
    imageFillBoundaries: List<Int>? = scene.imageFillBoundaries,
    val residentLevels: IntRange = 0..2,
    val coverage: FrameCoverage? = null,
    val streaming: Boolean = false,
    cancelled: () -> Boolean = { false },
) {
    companion object {
        // A window depends on the final camera. Only prepare camera-independent
        // data early and always re-evaluate the GPU budget before consuming it.
        fun streamingMode(scene: RenderScene, budget: Long, window: Boolean = false): Boolean? {
            val target = budget * 9 / 10
            val fills = scene.fillGpuBytes
            if (scene.lineGpuBytes.toLong() + fills <= target) return false
            if (window || scene.viewTwist != 0.0 || scene.levels.size < 3 || scene.levels[2].isEmpty()) return null
            return if (previewBytes(scene) + fills + 96L * 1024 * 1024 < target) true else null
        }

        // The native detail pool is at most 32 MiB for 8190-vertex packets.
        // Count only intersecting source tiles. Packet merges, alignment and the
        // raster guard can increase the required upload, never decrease it.
        fun exceedsDetailPool(scene: RenderScene, view: FrameCoverage): Boolean {
            val limit = 32L * 1024 * 1024
            if (scene.lineGpuBytes <= limit) return false
            var bytes = 0L
            scene.levels[2].forEachLineTile { _, _, count, minX, minY, maxX, maxY ->
                if (maxX >= view.left && minX <= view.right && maxY >= view.bottom && minY <= view.top) {
                    bytes += count.toLong() * scene.stride
                    if (bytes > limit) return true
                }
            }
            return false
        }

        fun previewBytes(scene: RenderScene): Long {
            var bytes = 0L
            for (level in 0 until minOf(2, scene.levels.size)) {
                scene.levels[level].forEachLineTile { _, _, count, _, _, _, _ ->
                    bytes += count.toLong() * scene.stride
                }
            }
            return bytes
        }

        // CPU packing only. The owner joins even when indexing fails, before
        // releasing any mapped section. A refused worker falls back to draw().
        fun startPacking(scene: RenderScene, budget: Long, active: () -> Boolean): java.util.concurrent.CompletableFuture<VulkanScene?>? {
            val mode = streamingMode(scene, budget) ?: return null
            val result = java.util.concurrent.CompletableFuture<VulkanScene?>()
            try {
                Thread({
                    try {
                        val packet = if (active()) VulkanScene(scene, streaming = mode, cancelled = { !active() }) else null
                        result.complete(packet?.takeIf { active() })
                    } catch (_: Exception) {
                        result.complete(null)
                    } catch (_: OutOfMemoryError) {
                        result.complete(null)
                    } catch (failure: Throwable) {
                        result.completeExceptionally(failure)
                    }
                }, "ScenePackets").start()
            } catch (_: OutOfMemoryError) {
                return null
            }
            return result
        }
    }

    val buffers = ArrayList<ByteBuffer>()
    private val ids = IdentityHashMap<ByteBuffer, Int>()

    private fun source(b: ByteBuffer): Int =
        ids[b]
            ?: buffers.size.also {
                ids[b] = it
                buffers.add(b)
            }

    private var values = FloatArray(8192)
    private var used = 0

    private fun matrix(
        a: Float, b: Float, c: Float, d: Float, x: Float, y: Float, screenMarker: Boolean = false,
    ) {
        check(used + 8 <= 8 * 1024 * 1024) { "Prototype transform budget exceeded" }
        if (used + 8 > values.size) values = values.copyOf(values.size * 2)
        values[used++] = a
        values[used++] = b
        values[used++] = c
        values[used++] = d
        values[used++] = x
        values[used++] = y
        values[used++] = if (screenMarker) 1f else 0f
        values[used++] = 0f
    }

    val records: ByteBuffer
    val models: ByteBuffer
    val pixels = scene.images.map { it.pixels }.toTypedArray()
    val images: IntArray
    val compactFillId: Int
    val sizes: IntArray
    val uploadSizes: IntArray
    val streamId: Int

    init {
        require(imageBoundaries == null || imageFillBoundaries == null) { "Ambiguous image ordering" }
        val sourceBoundaries = imageFillBoundaries?.toList()
        if (sourceBoundaries != null) require(sourceBoundaries.size == scene.images.size)
        // Explicit command offsets refer to the original placement groups.
        val prepared = ScenePackets(scene, sourceBoundaries?.toSet() ?: emptySet(), imageBoundaries == null, cancelled)
        if (cancelled()) throw InterruptedException()
        val full = FrameCoverage(-1e20f, -1e20f, 1e20f, 1e20f)
        val scale = kotlin.math.abs(scene.rootMatrix[0]).coerceAtLeast(1e-20f)
        val resolutions = floatArrayOf(256f, 2048f, 8192f)
        val upload = prepared.uploadPackets(full)
        fun packets(level: Int) = upload(resolutions[level] / scale)
        // Full streaming uses each preview list once. Slice its lines while
        // writing records, without copying each Packet and its containing list.
        // Windows can repeat a list across levels and must reuse those slices.
        val streamCursor = if (streaming && residentLevels == 0..2 && coverage == null) {
            scene.vertices.duplicate()
        } else null
        // Slices reference the same indexed mapping. Only logical offsets differ.
        data class LineRange(val first: Int, val count: Int)
        val compactSources = java.util.IdentityHashMap<ByteBuffer, LineRange>()
        if (scene.compactLines) compactSources[scene.vertices] = LineRange(0, scene.lineVertexCount)
        fun lineSlice(range: ByteBuffer, p: ScenePackets.Packet): ByteBuffer {
            if (scene.compactLines) return range.duplicate().order(p.data.order()).also {
                compactSources[it] = LineRange(p.first, p.count)
            }
            range.limit(p.data.limit())
            range.position(p.first * p.stride)
            range.limit((p.first + p.count) * p.stride)
            return range.slice().order(p.data.order())
        }
        val levels = if (residentLevels == 0..2 && (!streaming || streamCursor != null)) {
            resolutions.indices.map { packets(it) }
        } else {
            // The file interleaves detail levels. Slice only active tiles without heap copies.
            // A slice owns its bounds. Reuse one private cursor even when the
            // painter order jumps backwards through interleaved tile data.
            val range = scene.vertices.duplicate()
            val active = residentLevels.associateWith { level ->
                val all = packets(level)
                // Preserve fill/image order. Keep one offscreen packet for native
                // validation when the viewport is entirely outside the drawing.
                val visible = if (coverage == null) all else all.filter {
                    it.data !== scene.vertices || coverage.intersects(it.bounds)
                }
                val draws = visible.ifEmpty { all.take(1) }
                if (streaming && level == 2) return@associateWith draws
                draws.map { p ->
                    if (p.data !== scene.vertices) p else p.copy(data = lineSlice(range, p), first = 0)
                }
            }
            List(3) { active.getValue(it.coerceIn(residentLevels)) }
        }
        val count = levels.sumOf { it.size }
        val boundaries = sourceBoundaries?.let { indices ->
            levels.map { packets ->
                val fillCount = packets.indexOfFirst { !it.triangles }.let { if (it < 0) packets.size else it }
                indices.map { boundary ->
                    var low = 0
                    var high = fillCount
                    while (low < high) {
                        val middle = low + (high - low) / 2
                        if (packets[middle].fillOrderSegment < boundary) low = middle + 1 else high = middle
                    }
                    low
                }
            }
        } ?: imageBoundaries?.map { it.toList() }
        if (boundaries != null) {
            require(boundaries.size == 3) { "Expected three image-order levels" }
            for (level in levels.indices) {
                require(boundaries[level].size == scene.images.size) { "Image-order count mismatch" }
                require(boundaries[level].all { it in 0..levels[level].size }) {
                    "Image boundary outside resolved vector commands"
                }
            }
        }
        require(count in 0..1_000_000 && (count > 0 || scene.images.isNotEmpty())) { "Prototype command budget exceeded" }
        records = ByteBuffer.allocateDirect(count * 64).order(ByteOrder.nativeOrder())
        // Preserve the native 64-byte layout while avoiding sixteen direct
        // buffer calls per draw. The final two reserved words stay zero.
        val target = records.asIntBuffer()
        val batch = IntArray(minOf(count, 1024) * 16)
        var at = 0
        val modelIds = IdentityHashMap<FloatArray, Int>()
        val transformIds = IdentityHashMap<ByteBuffer, Int>()
        for ((level, list) in levels.withIndex()) for (p in list) {
            if (at == 0 && cancelled()) throw InterruptedException()
            val mode: Int
            val base: Int
            if (p.transforms != null) {
                mode = 2
                val data = p.transforms
                val start =
                    transformIds[data]
                        ?: (used / 8).also { id ->
                            transformIds[data] = id
                            for (at in 0 until data.limit() step 24) matrix(
                                data.getFloat(at),
                                data.getFloat(at + 4),
                                data.getFloat(at + 8),
                                data.getFloat(at + 12),
                                data.getFloat(at + 16),
                                data.getFloat(at + 20),
                                p.screenMarker,
                            )
                        }
                base = start + p.instanceOffset / 24
            } else {
                mode = if (p.palette == null) 0 else 1
                val data = p.palette ?: p.matrix
                base =
                    modelIds[data]
                        ?: (used / 8).also { id ->
                            modelIds[data] = id
                            for (at in data.indices step 9) matrix(
                                data[at],
                                data[at + 1],
                                data[at + 3],
                                data[at + 4],
                                data[at + 6],
                                data[at + 7],
                            )
                        }
            }
            // A center outside the viewport can still leave part of a symbol
            // visible. Keep the model bounds exact and clip that draw on GPU.
            val bounds = if (p.screenMarker) full else p.bounds
            if (streamCursor != null && level < 2 && p.data === scene.vertices) {
                // Native grid packing requires a unique source starting at zero.
                // A newly created slice never needs an identity lookup.
                batch[at] = buffers.size
                buffers.add(lineSlice(streamCursor, p))
                batch[at + 1] = 0
            } else {
                batch[at] = source(p.data)
                batch[at + 1] = p.first
            }
            batch[at + 2] = p.count
            batch[at + 3] = p.stride
            batch[at + 4] = if (p.triangles) 1 else 0
            batch[at + 5] = base
            batch[at + 6] = mode
            batch[at + 7] = if (mode == 2) p.instances else 1
            batch[at + 8] = bounds.left.toRawBits()
            batch[at + 9] = bounds.bottom.toRawBits()
            batch[at + 10] = bounds.right.toRawBits()
            batch[at + 11] = bounds.top.toRawBits()
            batch[at + 12] = level
            batch[at + 13] = if (mode == 2) p.instances else (p.palette?.size ?: 9) / 9
            at += 16
            if (at == batch.size) {
                target.put(batch)
                at = 0
            }
        }
        if (at > 0) target.put(batch, 0, at)
        check(!target.hasRemaining())
        // The descriptor remains valid even when only image geometry is drawn.
        if (used == 0) matrix(1f, 0f, 0f, 1f, 0f, 0f)
        models = ByteBuffer.allocateDirect(used * 4).order(ByteOrder.nativeOrder())
        models.asFloatBuffer().put(values, 0, used)
        values = FloatArray(0)
        images =
            scene.images
                .flatMapIndexed { index, image ->
                    val metadata = listOf(image.width, image.height, source(image.vertices), image.vertices.limit() / 16)
                    if (boundaries == null) metadata
                    else metadata + boundaries.map { it[index] }
                }
                .toIntArray()
        streamId = if (streaming) ids[scene.vertices] ?: -1 else -1
        val fillIndex = if (scene.compactFills) ids[scene.fills] ?: -1 else -1
        // -1 is absent. Lower values identify a shared-edge buffer.
        compactFillId = if (scene.sharedFillVertices > 0 && fillIndex >= 0) -2 - fillIndex else fillIndex
        // Negative GPU lengths identify chain sources. The second half carries
        // their starting segment indices for preview and viewport windows.
        uploadSizes = IntArray(buffers.size * 2)
        sizes = IntArray(buffers.size) { i ->
            val range = compactSources[buffers[i]]
            val blockBytes = scene.blocks.packedBytes(buffers[i])
            val length = when {
                i == fillIndex -> scene.fillGpuBytes
                blockBytes != null -> blockBytes
                range != null -> range.count * 12
                else -> buffers[i].limit()
            }
            uploadSizes[i] = if (range != null) -length else length
            // A negative start is reserved for independently indexed block fills.
            if (blockBytes != null) uploadSizes[buffers.size + i] = -1
            else if (range != null) uploadSizes[buffers.size + i] = range.first / 2
            length
        }
    }
}

internal object VulkanNative {
    external fun layers(handle: Long, palette: IntArray)
    init {
        System.loadLibrary("cgretained")
    }

    external fun buildRoot(bounds: DoubleArray, ids: IntArray, treeBounds: DoubleArray, links: IntArray): Boolean
    external fun prepareDevice(): Long
    external fun begin(device: Long, surface: android.view.Surface, records: ByteBuffer, budget: Long): Long
    external fun upload(
        handle: Long,
        buffers: Array<ByteBuffer>,
        sizes: IntArray,
        models: ByteBuffer,
        pixels: Array<ByteBuffer>,
        images: IntArray,
        streamId: Int,
        mainLines: Int,
        cache: ByteArray?,
        compactFillId: Int,
    ): Boolean

    external fun completeLines(handle: Long, lines: ByteBuffer)

    external fun pipelineCache(handle: Long): ByteArray?
    external fun detachTab(handle: Long, limit: Long): Long
    external fun attachTab(handle: Long, surface: android.view.Surface, limit: Long): Boolean
    // -1 requires a smaller window, 0 reschedules, 1 is a hit, 2 completed a copy.
    external fun stream(handle: Long, vertices: ByteBuffer, sx: Float, sy: Float, x: Float, y: Float, trim: Boolean, residentOnly: Boolean = false): Int

    external fun motionDetail(handle: Long, frameMs: Float): Boolean
    external fun acquire(handle: Long): Int
    external fun waitForSlot(handle: Long): Boolean
    external fun pickBatch(buffer: ByteBuffer, first: Int, count: Int, matrix: FloatArray,
        rows: DoubleArray, x: Double, y: Double, radius: Double, guard: Double,
        modelOnly: Boolean, state: DoubleArray, size: Int, visibility: ByteBuffer?, compact: Boolean = false): Int
    external fun pickChunk(buffer: ByteBuffer, first: Int, count: Int, matrix: FloatArray,
        x: Double, y: Double, max2: Double, modelOnly: Boolean, rows: DoubleArray,
        visibility: ByteBuffer?, compact: Boolean = false): Int
    external fun pickTile(buffer: ByteBuffer, first: Int, count: Int, matrix: FloatArray, rows: DoubleArray, compact: Boolean = false): Int
    // 0 retries, 1 submitted the requested level, 2 may contain simplified blocks.
    external fun draw(handle: Long, sx: Float, sy: Float, px: Float, py: Float, level: Int,
        gridX: Float, gridY: Float, step: Float, radius: Float, ink: Int, moving: Boolean, hiddenSlot: Int,
        stageOnly: Boolean = false, rotation: Double = 0.0): Int

    external fun markup(handle: Long, data: ByteArray?, version: Long)
    external fun hasWeightedPreview(handle: Long): Boolean
    external fun style(handle: Long, color: Int, light: Boolean, lineweights: Boolean)

    external fun capture(handle: Long, path: String)

    external fun stats(handle: Long): String

    external fun resize(handle: Long, surface: android.view.Surface?): Boolean
    external fun destroy(handle: Long)
}
