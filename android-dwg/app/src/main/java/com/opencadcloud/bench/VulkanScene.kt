package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

/**
 * Immutable scene bridge: source bytes, shared meshes, transforms and painter order stay
 * authoritative.
 */
internal class VulkanScene(
    scene: RenderScene,
    // Explicit Vulkan-only development input: one boundary per image for each
    // resolved detail level. Null keeps the legacy background-image contract.
    // Non-null selects straight RGBA8 source-over blending for all images;
    // callers must not supply premultiplied pixel payloads through this path.
    imageBoundaries: List<List<Int>>? = null,
    // Alternative: indices in source fillCommands, before fill reordering,
    // instancing and merging. Currently inserts among fills only, not lines.
    imageFillBoundaries: List<Int>? = scene.imageFillBoundaries,
) {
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

    private fun matrix(a: Float, b: Float, c: Float, d: Float, x: Float, y: Float) {
        check(used + 8 <= 8 * 1024 * 1024) { "Prototype transform budget exceeded" }
        if (used + 8 > values.size) values = values.copyOf(values.size * 2)
        values[used++] = a
        values[used++] = b
        values[used++] = c
        values[used++] = d
        values[used++] = x
        values[used++] = y
        values[used++] = 0f
        values[used++] = 0f
    }

    val records: ByteBuffer
    val models: ByteBuffer
    val pixels = scene.images.map { it.pixels }.toTypedArray()
    val images: IntArray
    val sizes: IntArray

    init {
        require(imageBoundaries == null || imageFillBoundaries == null) { "Ambiguous image ordering" }
        val sourceBoundaries = imageFillBoundaries?.toList()
        if (sourceBoundaries != null) require(sourceBoundaries.size == scene.images.size)
        val prepared = ScenePackets(scene, sourceBoundaries?.toSet() ?: emptySet())
        val full = FrameCoverage(-1e20f, -1e20f, 1e20f, 1e20f)
        val scale = kotlin.math.abs(scene.rootMatrix[0]).coerceAtLeast(1e-20f)
        val levels =
            floatArrayOf(256f, 2048f, 8192f).map {
                prepared.visible(full, it / scale).asSequence().toList()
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
        val modelIds = IdentityHashMap<FloatArray, Int>()
        val transformIds = IdentityHashMap<ByteBuffer, Int>()
        for ((level, list) in levels.withIndex()) for (p in list) {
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
            records
                .putInt(source(p.data))
                .putInt(p.first)
                .putInt(p.count)
                .putInt(p.stride)
                .putInt(if (p.triangles) 1 else 0)
                .putInt(base)
                .putInt(mode)
                .putInt(if (mode == 2) p.instances else 1)
                .putFloat(p.bounds.left)
                .putFloat(p.bounds.bottom)
                .putFloat(p.bounds.right)
                .putFloat(p.bounds.top)
                .putInt(level)
                .putInt(if (mode == 2) p.instances else (p.palette?.size ?: 9) / 9)
                .putInt(0)
                .putInt(0)
        }
        records.flip()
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
        sizes = buffers.map { it.limit() }.toIntArray()
    }
}

internal object VulkanNative {
    init {
        System.loadLibrary("cgretained")
    }

    external fun create(
        surface: android.view.Surface,
        buffers: Array<ByteBuffer>,
        sizes: IntArray,
        records: ByteBuffer,
        models: ByteBuffer,
        pixels: Array<ByteBuffer>,
        images: IntArray,
        budget: Long,
    ): Long

    external fun draw(handle: Long, sx: Float, sy: Float, px: Float, py: Float, level: Int): Boolean

    external fun style(handle: Long, color: Int, light: Boolean)

    external fun capture(handle: Long, path: String)

    external fun stats(handle: Long): String

    external fun resize(handle: Long): Boolean
    external fun destroy(handle: Long)
}
