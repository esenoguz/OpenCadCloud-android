package com.opencadcloud.bench

import java.io.File

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class SceneMemoryException : RuntimeException("Görüntü için yeterli boş RAM yok.")

data class RenderTile(
    val first: Int,
    val count: Int,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val detailSize: Float = Float.POSITIVE_INFINITY,
) {
    fun intersects(left: Float, bottom: Float, right: Float, top: Float) =
        maxX >= left && minX <= right && maxY >= bottom && minY <= top
}

data class FillCommand(val instance: Int, val tile: RenderTile)

class RenderScene(
    val vertices: ByteBuffer,
    val levels: List<List<RenderTile>>,
    val fills: ByteBuffer? = null,
    val stride: Int = 12,
    val blocks: BlockMeshes = BlockMeshes(emptyList(), emptyList()),
    private val cool: (ByteBuffer) -> Unit = {},
    val rootMatrix: FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    providedFills: List<FillCommand>? = null,
    images: List<EmbeddedImage> = emptyList(),
    imageFillBoundaries: List<Int>? = null,
    val volatileStorage: Boolean = false,
) {
    internal var markupSlots: org.json.JSONObject? = null
    internal var gpuLayers: GpuLayers? = null
    internal var unusedLayers: Set<String> = emptySet()

    // Only the file reader supplies a page-release callback for mapped buffers.
    internal fun releaseUploadedBlocks() = blocks.releaseUploadedPages(cool)

    internal fun releaseUploadedPages() {
        if (vertices.isReadOnly) cool(vertices)
        fills?.let { if (it.isReadOnly) cool(it) }
    }

    val images: List<EmbeddedImage> = java.util.Collections.unmodifiableList(ArrayList(images))
    val fillTiles: List<RenderTile> =
        providedFills?.filter { it.instance < 0 }?.map { it.tile }
            ?: fills?.let { buffer ->
                val tiles = mutableListOf<RenderTile>()
                val count = buffer.limit() / stride
                var first = 0
                while (first < count) {
                    val end = minOf(first + 384, count)
                    var left = Float.POSITIVE_INFINITY
                    var bottom = left
                    var right = Float.NEGATIVE_INFINITY
                    var top = right
                    for (i in first until end) {
                        val x = buffer.getFloat(i * stride)
                        val y = buffer.getFloat(i * stride + 4)
                        require(x.isFinite() && y.isFinite())
                        left = minOf(left, x)
                        bottom = minOf(bottom, y)
                        right = maxOf(right, x)
                        top = maxOf(top, y)
                    }
                    var detail = 0f
                    for (i in first until end step 3) {
                        val x0 = buffer.getFloat(i * stride)
                        val y0 = buffer.getFloat(i * stride + 4)
                        val x1 = buffer.getFloat((i + 1) * stride)
                        val y1 = buffer.getFloat((i + 1) * stride + 4)
                        val x2 = buffer.getFloat((i + 2) * stride)
                        val y2 = buffer.getFloat((i + 2) * stride + 4)
                        detail =
                            maxOf(
                                detail,
                                maxOf(x0, x1, x2) - minOf(x0, x1, x2),
                                maxOf(y0, y1, y2) - minOf(y0, y1, y2),
                            )
                    }
                    tiles.add(RenderTile(first, end - first, left, bottom, right, top, detail))
                    first = end
                    if (tiles.size % 2048 == 0) cool(buffer)
                }
                cool(buffer)
                tiles
            }
            ?: emptyList()
    val fillCommands: List<FillCommand> = java.util.Collections.unmodifiableList(
        ArrayList(providedFills ?: fillTiles.map { FillCommand(-1, it) }))
    /** Null retains legacy background images. Otherwise each straight-RGBA image
     * is inserted before this source fill index; size means after all fills and
     * before lines. This is not arbitrary entity ordering or a disk-cache format. */
    val imageFillBoundaries: List<Int>? = imageFillBoundaries?.let {
        require(it.size == this.images.size && it.size <= 100000) { "Image-order count mismatch" }
        require(it.all { boundary -> boundary in 0..fillCommands.size }) { "Invalid source image boundary" }
        java.util.Collections.unmodifiableList(ArrayList(it))
    }
    val renderFillCommands by lazy { FillBatchOrder.reorder(fillCommands, blocks) }
    val fillVisibility by lazy { FillVisibility(renderFillCommands, blocks) }
    private val orderedImageIndices = this.imageFillBoundaries?.let { boundaries ->
        boundaries.indices.sortedWith(compareBy<Int> { boundaries[it] }.thenBy { it })
    }

    /** Direct fallback traverses original fills without allocating a packet scene.
     * The consumer must flush pending vector batches before drawing each image. */
    internal fun visitOrderedFills(fill: (FillCommand) -> Unit, image: (Int) -> Unit) {
        val boundaries = checkNotNull(imageFillBoundaries)
        val indices = checkNotNull(orderedImageIndices)
        var next = 0
        for (boundary in 0..fillCommands.size) {
            while (next < indices.size && boundaries[indices[next]] == boundary) image(indices[next++])
            if (boundary < fillCommands.size) fill(fillCommands[boundary])
        }
    }

    companion object {
        internal const val MIN_SCENE_BYTES = 8L * 1024 * 1024

        fun level(pixelsPerModelUnit: Float): Int =
            when {
                pixelsPerModelUnit <= 512f -> 0
                pixelsPerModelUnit <= 4096f -> 1
                else -> 2
            }

        fun read(file: File, allowedBytes: Long, cool: (ByteBuffer) -> Unit = {},
                 source: SceneInput? = null): RenderScene =
            (source ?: SceneInput()).reader(file).use { f ->
                val head = ByteArray(16)
                f.readFully(head)
                val h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                require(h.int == 0x43475431)
                val version = h.int
                require(version == 1 || version == 2) { "Geçersiz görüntü önbelleği" }
                val stride = 12
                val tileSize = 28
                val vertices = h.int
                val tiles = h.int
                require(vertices >= 0 && vertices % 2 == 0 && tiles in 0..1000000)
                val frame =
                    if (version == 2)
                        ByteArray(16)
                            .also { f.readFully(it) }
                            .let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
                    else null
                val rootScale = frame?.float ?: 1f
                val rootX = frame?.float ?: 0f
                val rootY = frame?.float ?: 0f
                require(
                    rootScale.isFinite() && rootScale > 0 && rootX.isFinite() && rootY.isFinite()
                )
                val matrix = floatArrayOf(rootScale, 0f, 0f, 0f, rootScale, 0f, rootX, rootY, 1f)
                val offset = if (version == 2) 32L else 16L + tiles * tileSize.toLong()
                val bytes = vertices * stride.toLong()
                if (allowedBytes < MIN_SCENE_BYTES) throw SceneMemoryException()
                require(bytes <= Int.MAX_VALUE - 8L) {
                    "Görüntü boyutu desteklenen aralığı aşıyor."
                }
                require(f.length() == offset + bytes)
                val raw =
                    if (version == 2)
                        (source ?: SceneInput()).bytes(File(file.path.substringBeforeLast('.') + ".tileindex"), tiles.toLong() * tileSize).also {
                            require(it.size == tiles * tileSize)
                        }
                    else ByteArray(tiles * tileSize).also { f.readFully(it) }
                val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val levels = List(3) { mutableListOf<RenderTile>() }
                repeat(tiles) {
                    val level = b.int
                    val first = b.int
                    val count = b.int
                    val t =
                        RenderTile(
                            first,
                            count,
                            b.float * rootScale + rootX,
                            b.float * rootScale + rootY,
                            b.float * rootScale + rootX,
                            b.float * rootScale + rootY,
                        )
                    require(
                        level in 0..2 &&
                            first >= 0 &&
                            count >= 0 &&
                            count % 2 == 0 &&
                            first.toLong() + count <= vertices
                    )
                    if (count > 0) {
                        require(
                            t.minX.isFinite() &&
                                t.minY.isFinite() &&
                                t.maxX.isFinite() &&
                                t.maxY.isFinite() &&
                                t.minX <= t.maxX &&
                                t.minY <= t.maxY
                        )
                        levels[level].add(t)
                    }
                }
                val fillFile = File(file.path.substringBeforeLast('.') + ".fill")
                val fills =
                    if (source != null || fillFile.isFile)
                        (source ?: SceneInput()).reader(fillFile).use { input ->
                            val count = Integer.reverseBytes(input.readInt())
                            val size = count * stride.toLong()
                            require(
                                count >= 0 &&
                                    count % 3 == 0 &&
                                    size < Int.MAX_VALUE &&
                                    input.length() == size + 4
                            ) {
                                "Geçersiz dolgu önbelleği"
                            }
                            // File-backed storage is paged into the bounded GPU working set.
                            if (size == 0L) null
                            else
                                input.channel
                                    .map(FileChannel.MapMode.READ_ONLY, 4, size)
                                    .order(ByteOrder.nativeOrder())
                        }
                    else null
                val blocks = BlockMeshes.read(File(file.path.substringBeforeLast('.') + ".blocks"), source)
                val commands =
                    if (version == 2) {
                        val raw =
                            (source ?: SceneInput()).bytes(File(file.path.substringBeforeLast('.') + ".fillorder"))
                        require(raw.size % 28 == 0)
                        val data = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                        List(raw.size / 28) {
                            val id = data.int
                            val first = data.int
                            val count = data.int
                            val tile =
                                RenderTile(
                                    first,
                                    count,
                                    data.float * rootScale + rootX,
                                    data.float * rootScale + rootY,
                                    data.float * rootScale + rootX,
                                    data.float * rootScale + rootY,
                                )
                            if (id < 0) {
                                require(
                                    id == -1 &&
                                        first >= 0 &&
                                        count > 0 &&
                                        count % 3 == 0 &&
                                        (first.toLong() + count) * 12 <= (fills?.limit() ?: 0)
                                )
                                require(
                                    tile.minX.isFinite() &&
                                        tile.minY.isFinite() &&
                                        tile.maxX.isFinite() &&
                                        tile.maxY.isFinite()
                                )
                            } else
                                require(
                                    id in blocks.placements.indices &&
                                        blocks.placements[id].flags and 2 != 0
                                )
                            FillCommand(id, tile)
                        }
                    } else null
                RenderScene(
                    if (bytes == 0L) ByteBuffer.allocateDirect(0)
                    else
                        f.channel
                            .map(FileChannel.MapMode.READ_ONLY, offset, bytes)
                            .order(ByteOrder.nativeOrder()),
                    levels,
                    fills,
                    stride,
                    blocks,
                    cool,
                    matrix,
                    commands,
                    EmbeddedImage.read(File(file.path.substringBeforeLast('.') + ".images"), source),
                    volatileStorage = source != null,
                )
            }
    }
}
