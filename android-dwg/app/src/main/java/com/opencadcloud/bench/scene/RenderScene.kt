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

// Levels can be interleaved on disk. Append in source order without a
// sizing pass or copying growing arrays. Only random access needs an object.
internal class PackedLineTiles(val pageSize: Int) : AbstractList<RenderTile>(), RandomAccess {
    class Page(capacity: Int) {
        val ranges = IntArray(capacity * 2)
        val bounds = FloatArray(capacity * 4)
    }

    val pages = ArrayList<Page>()
    override var size = 0
        private set

    fun append(first: Int, count: Int, left: Float, bottom: Float, right: Float, top: Float) {
        val slot = size % pageSize
        if (slot == 0) pages.add(Page(pageSize))
        val page = pages.last()
        page.ranges[slot * 2] = first
        page.ranges[slot * 2 + 1] = count
        page.bounds[slot * 4] = left
        page.bounds[slot * 4 + 1] = bottom
        page.bounds[slot * 4 + 2] = right
        page.bounds[slot * 4 + 3] = top
        size++
    }

    override fun get(index: Int): RenderTile {
        if (index !in indices) throw IndexOutOfBoundsException()
        val page = pages[index / pageSize]
        val slot = index % pageSize
        val at = slot * 4
        return RenderTile(
            page.ranges[slot * 2], page.ranges[slot * 2 + 1],
            page.bounds[at], page.bounds[at + 1], page.bounds[at + 2], page.bounds[at + 3],
        )
    }
}

internal inline fun List<RenderTile>.forEachLineTile(
    visit: (id: Int, first: Int, count: Int, minX: Float, minY: Float, maxX: Float, maxY: Float) -> Unit,
) {
    if (this !is PackedLineTiles) {
        forEachIndexed { id, t -> visit(id, t.first, t.count, t.minX, t.minY, t.maxX, t.maxY) }
        return
    }
    var id = 0
    for (page in pages) {
        val end = minOf(pageSize, size - id)
        for (slot in 0 until end) {
            val at = slot * 4
            visit(
                id++, page.ranges[slot * 2], page.ranges[slot * 2 + 1],
                page.bounds[at], page.bounds[at + 1], page.bounds[at + 2], page.bounds[at + 3],
            )
        }
    }
}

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
    internal var viewTwist: Double = 0.0
    internal var markupSlots: org.json.JSONObject? = null
    internal var penHandles: org.json.JSONArray? = null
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

        // Tile and fill-order descriptors share a 7-word little-endian
        // layout. Decode bounded chunks without copying the whole index.
        private inline fun descriptors(
            reader: SceneInput.Reader, records: Int, scale: Float, x: Float, y: Float,
            emit: (Int, Int, Int, Float, Float, Float, Float) -> Unit,
        ) {
            val raw = ByteArray(minOf(records, 1024) * 28)
            val input = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val words = IntArray(input.capacity())
            var remaining = records
            while (remaining > 0) {
                val chunk = minOf(remaining, 1024)
                reader.readFully(raw, 0, chunk * 28)
                remaining -= chunk
                val used = chunk * 7
                input.rewind()
                input.get(words, 0, used)
                for (i in 0 until used step 7) {
                    emit(
                        words[i], words[i + 1], words[i + 2],
                        Float.fromBits(words[i + 3]) * scale + x,
                        Float.fromBits(words[i + 4]) * scale + y,
                        Float.fromBits(words[i + 5]) * scale + x,
                        Float.fromBits(words[i + 6]) * scale + y,
                    )
                }
            }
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
                val levels = List(3) { PackedLineTiles(tiles.coerceIn(1, 1024)) }
                fun readLevels(reader: SceneInput.Reader) {
                    descriptors(reader, tiles, rootScale, rootX, rootY) { level, first, count, l, b, r, t ->
                        require(
                            level in 0..2 && first >= 0 && count >= 0 &&
                                count % 2 == 0 && first.toLong() + count <= vertices
                        )
                        if (count > 0) {
                            require(l.isFinite() && b.isFinite() && r.isFinite() && t.isFinite())
                            require(l <= r && b <= t)
                            levels[level].append(first, count, l, b, r, t)
                        }
                    }
                }
                if (version == 2) {
                    val index = File(file.path.substringBeforeLast('.') + ".tileindex")
                    (source ?: SceneInput()).reader(index).use { input ->
                        require(input.length() == tiles.toLong() * tileSize)
                        readLevels(input)
                    }
                } else readLevels(f)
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
                    if (version == 2) (source ?: SceneInput()).reader(
                        File(file.path.substringBeforeLast('.') + ".fillorder")
                    ).use { input ->
                        val length = input.length()
                        require(length in 0L..(Int.MAX_VALUE - 8L) && length % tileSize == 0L)
                        val records = length.toInt() / tileSize
                        val result = ArrayList<FillCommand>(records)
                        descriptors(input, records, rootScale, rootX, rootY) { id, first, count, l, b, r, t ->
                            if (id < 0) {
                                require(
                                    id == -1 &&
                                        first >= 0 &&
                                        count > 0 &&
                                        count % 3 == 0 &&
                                        (first.toLong() + count) * 12 <= (fills?.limit() ?: 0)
                                )
                                require(l.isFinite() && b.isFinite() && r.isFinite() && t.isFinite())
                            } else
                                require(
                                    id in blocks.placements.indices &&
                                        blocks.placements[id].flags and 2 != 0
                                )
                            result.add(FillCommand(id, RenderTile(first, count, l, b, r, t)))
                        }
                        result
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
