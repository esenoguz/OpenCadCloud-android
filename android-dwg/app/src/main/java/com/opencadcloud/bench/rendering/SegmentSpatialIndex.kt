package com.opencadcloud.bench

import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.math.*

/** Two-level immutable BVH. Mesh coordinates are indexed once, never expanded per placement. */
internal class SegmentSpatialIndex(private val scene: RenderScene, saved: ByteBuffer? = null) {
    private class Entry(val box: DoubleArray, val first: Int, val end: Int)

    private class Node(
        val box: DoubleArray,
        val from: Int,
        val until: Int,
        val left: Node?,
        val right: Node?,
    )

    private interface Search {
        fun query(box: DoubleArray, visit: (Entry) -> Unit)
    }

    private class Tree : Search {
        private val boxes: DoubleArray
        private val ranges: IntArray
        private val nodeBoxes: DoubleArray
        private val nodes: IntArray

        constructor(bounds: DoubleArray, ids: IntArray, treeBounds: DoubleArray, links: IntArray) {
            boxes = bounds
            ranges = ids
            nodeBoxes = treeBounds
            nodes = links
        }

        constructor(entries: MutableList<Entry>) {
            fun build(from: Int, until: Int, sortedAxis: Int = -1): Node? {
                if (from == until) return null
                val box =
                    doubleArrayOf(
                        Double.POSITIVE_INFINITY,
                        Double.POSITIVE_INFINITY,
                        Double.NEGATIVE_INFINITY,
                        Double.NEGATIVE_INFINITY,
                    )
                for (i in from until until) for (k in 0..3) box[k] =
                    if (k < 2) min(box[k], entries[i].box[k]) else max(box[k], entries[i].box[k])
                if (until - from <= 8) return Node(box, from, until, null, null)
                val axis = if (box[2] - box[0] >= box[3] - box[1]) 0 else 1
                // A child range is already stable-sorted on its parent's axis.
                if (axis != sortedAxis) entries.subList(from, until).sortWith { a, b ->
                    val x = a.box[axis] + a.box[axis + 2]
                    val y = b.box[axis] + b.box[axis + 2]
                    x.compareTo(y)
                }
                val mid = (from + until) / 2
                return Node(box, from, until, build(from, mid, axis), build(mid, until, axis))
            }
            val root = build(0, entries.size)
            fun count(node: Node?): Int =
                if (node == null) 0 else 1 + count(node.left) + count(node.right)
            val n = count(root)
            nodeBoxes = DoubleArray(n * 4)
            nodes = IntArray(n * 4)
            var next = 0
            fun pack(node: Node?): Int {
                if (node == null) return -1
                val at = next++
                for (k in 0..3) nodeBoxes[at * 4 + k] = node.box[k]
                nodes[at * 4] = node.from
                nodes[at * 4 + 1] = node.until
                nodes[at * 4 + 2] = pack(node.left)
                nodes[at * 4 + 3] = pack(node.right)
                return at
            }
            pack(root)
            boxes = DoubleArray(entries.size * 4)
            ranges = IntArray(entries.size * 2)
            entries.forEachIndexed { i, e ->
                for (k in 0..3) boxes[i * 4 + k] = e.box[k]
                ranges[i * 2] = e.first
                ranges[i * 2 + 1] = e.end
            }
            // Retain primitive storage only: hundreds of thousands of immutable objects
            // otherwise lengthen concurrent GC during renderer image allocation.
        }

        val packedSize get() = 8L + 20L * ranges.size + 12L * nodes.size

        fun write(out: DataOutputStream) {
            out.writeInt(ranges.size / 2)
            out.writeInt(nodes.size / 4)
            boxes.forEach { out.writeDouble(it) }
            ranges.forEach { out.writeInt(it) }
            nodeBoxes.forEach { out.writeDouble(it) }
            nodes.forEach { out.writeInt(it) }
        }

        // Only decode the fixed balanced topology emitted by build(). Never
        // follow unvalidated node pointers from disk, even for a valid CRC.
        constructor(input: ByteBuffer, maxEntries: Int, valid: (Int, Int) -> Boolean) {
            val count = input.int
            val n = input.int
            require(count in 0..maxEntries && n in 0..count)
            require(count * 40L + n * 48L <= input.remaining())
            fun bounds(length: Int): DoubleArray {
                val result = DoubleArray(length)
                input.asDoubleBuffer().get(result)
                input.position(input.position() + length * 8)
                require(result.all { it.isFinite() })
                return result
            }
            fun integers(length: Int): IntArray {
                val result = IntArray(length)
                input.asIntBuffer().get(result)
                input.position(input.position() + length * 4)
                return result
            }
            boxes = bounds(count * 4)
            ranges = integers(count * 2)
            for (i in ranges.indices step 2) require(valid(ranges[i], ranges[i + 1]))
            nodeBoxes = bounds(n * 4)
            nodes = integers(n * 4)
            var next = 0
            fun verify(from: Int, until: Int) {
                val at = next++ * 4
                require(at < nodes.size && nodes[at] == from && nodes[at + 1] == until)
                if (until - from <= 8) {
                    require(nodes[at + 2] == -1 && nodes[at + 3] == -1)
                } else {
                    val mid = (from + until) / 2
                    require(nodes[at + 2] == next)
                    verify(from, mid)
                    require(nodes[at + 3] == next)
                    verify(mid, until)
                }
            }
            if (count > 0) verify(0, count)
            require(next == n)
        }

        fun all(visit: (Entry) -> Unit) {
            for (i in ranges.indices step 2) visit(Entry(EMPTY, ranges[i], ranges[i + 1]))
        }

        override fun query(box: DoubleArray, visit: (Entry) -> Unit) {
            fun intersects(bounds: DoubleArray, at: Int) =
                bounds[at + 2] >= box[0] &&
                    bounds[at] <= box[2] &&
                    bounds[at + 3] >= box[1] &&
                    bounds[at + 1] <= box[3]
            fun walk(node: Int) {
                if (node < 0 || !intersects(nodeBoxes, node * 4)) return
                val at = node * 4
                if (nodes[at + 2] < 0) {
                    for (i in nodes[at] until nodes[at + 1]) if (intersects(boxes, i * 4))
                        visit(Entry(EMPTY, ranges[i * 2], ranges[i * 2 + 1]))
                } else {
                    walk(nodes[at + 2])
                    walk(nodes[at + 3])
                }
            }
            if (nodes.isNotEmpty()) walk(0)
        }

        companion object {
            private val EMPTY = DoubleArray(0)
        }
    }

    private val meshes: List<Lazy<Tree>>
    private val eager = scene.blocks.meshes.indices.filter { scene.blocks.meshes[it].limit() >= EAGER_BYTES }

    internal fun write(out: DataOutputStream, limit: Long = MAX_BYTES): Boolean {
        val size = 8L + root.packedSize + eager.sumOf { 4L + meshes[it].value.packedSize }
        if (size > limit) return false
        out.writeInt(MAGIC)
        out.writeInt(eager.size)
        eager.forEach { id ->
            out.writeInt(id)
            meshes[id].value.write(out)
        }
        root.write(out)
        return true
    }

    companion object {
        @Volatile private var nativeAvailable = true
        private const val MAGIC = 0x42564831 // BVH1
        private const val EAGER_BYTES = 1024 * 1024
        const val MAX_BYTES = 12L * 1024 * 1024
    }

    private val root: Tree
    private val tiles = scene.levels.lastOrNull { it.isNotEmpty() }.orEmpty()
    // The decoder already computed the outer bounds. Index detailed chunks only
    // for tiles hit by snap queries. Cache at most 512 tiles of 4096 vertices.
    private val details = object : LinkedHashMap<Int, Search>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Search>) = size > 512
    }

    // World-space tile chunks only. The native path preserves the tree's
    // leaf order so equal-distance candidates retain the same priority.
    private class FlatTile(val rows: DoubleArray, val tile: RenderTile) : Search {
        override fun query(box: DoubleArray, visit: (Entry) -> Unit) {
            for (i in 0 until rows.size step 5) {
                if (rows[i + 2] < box[0] || rows[i] > box[2] ||
                    rows[i + 3] < box[1] || rows[i + 1] > box[3]) continue
                val start = tile.first + rows[i + 4].toInt()
                visit(Entry(EMPTY, start, min(start + 64, tile.first + tile.count)))
            }
        }
        companion object {
            private val EMPTY = DoubleArray(0)
        }
    }

    private fun flat(tile: RenderTile): Search? {
        if (tile.count !in 2..4096 || scene.stride != 12 || !scene.vertices.isDirect ||
            scene.vertices.order() != java.nio.ByteOrder.LITTLE_ENDIAN ||
            tile.first < 0 || tile.first.toLong() + tile.count > scene.lineVertexCount ||
            !nativeAvailable) return null
        val rows = DoubleArray(((tile.count + 63) / 64) * 5)
        val n = try {
            VulkanNative.pickTile(scene.vertices, tile.first, tile.count, scene.rootMatrix, rows, scene.compactLines)
        } catch (_: LinkageError) {
            nativeAvailable = false
            return null
        }
        if (n < 0) return null
        return FlatTile(if (n * 5 == rows.size) rows else rows.copyOf(n * 5), tile)
    }

    private fun detail(id: Int): Search = synchronized(details) {
        details[id]?.let { return@synchronized it }
        val tile = tiles[id]
        val index = flat(tile) ?: Tree(
            chunks(scene.vertices, tile.first, tile.first + tile.count, scene.stride, scene.rootMatrix)
        )
        if (tile.count <= 4096) details[id] = index
        index
    }

    init {
        if (saved != null) require(saved.int == MAGIC && saved.int == eager.size)
        meshes = scene.blocks.meshes.mapIndexed { id, buffer ->
            val end = buffer.limit() / 12
            if (buffer.limit() < EAGER_BYTES) {
                lazy { Tree(chunks(buffer, 0, end, 12, null)) }
            } else if (saved == null) {
                lazyOf(Tree(chunks(buffer, 0, end, 12, null)))
            } else {
                require(saved.int == id)
                lazyOf(Tree(saved, (end + 63) / 64) { first, last ->
                    first in 0 until end && first % 64 == 0 && last == min(first + 64, end)
                })
            }
        }
        root = if (saved == null) buildRoot() else {
            val placements = scene.blocks.placements
            val expected = tiles.size + placements.count { it.flags and 1 != 0 }
            require(saved.getInt(saved.position()) == expected)
            Tree(saved, expected) { id, end ->
                end == 0 && (id in tiles.indices ||
                    (id < 0 && id >= -placements.size && placements[-id - 1].flags and 1 != 0))
            }.also { require(!saved.hasRemaining()) }
        }
    }

    private fun buildRoot(): Tree {
        val entries = mutableListOf<Entry>()
        // RenderScene stores transformed bounds as floats. Expand for both
        // multiply and add rounding, including cancellation near the origin.
        fun margin(a: Float, b: Float, offset: Float): Double =
            4.0 * (Math.ulp(max(abs(a), abs(b))).toDouble() + Math.ulp(offset))
        // Keep the same stable median splits, traversal order and serialized
        // layout as Tree(entries), without per-tile objects on large drawings.
        val placements = scene.blocks.placements
        val n = tiles.size + placements.count { it.flags and 1 != 0 }
        if (n in 4096..250000 && SnapGridValidation.native) {
            fun nodeCount(size: Int): Int = if (size <= 8) 1 else
                1 + nodeCount(size / 2) + nodeCount(size - size / 2)
            val count = nodeCount(n)
            val bounds = DoubleArray(n * 4)
            val ids = IntArray(n * 2)
            val treeBounds = DoubleArray(count * 4)
            val links = IntArray(count * 4)
            tiles.forEachLineTile { id, _, _, left, bottom, right, top ->
                val dx = margin(left, right, scene.rootMatrix[6])
                val dy = margin(bottom, top, scene.rootMatrix[7])
                bounds[id * 4] = left - dx
                bounds[id * 4 + 1] = bottom - dy
                bounds[id * 4 + 2] = right + dx
                bounds[id * 4 + 3] = top + dy
                ids[id * 2] = id
            }
            var next = tiles.size
            placements.forEachIndexed { i, p ->
                if (p.flags and 1 != 0) {
                    bounds[next * 4] = p.bounds.minX.toDouble()
                    bounds[next * 4 + 1] = p.bounds.minY.toDouble()
                    bounds[next * 4 + 2] = p.bounds.maxX.toDouble()
                    bounds[next * 4 + 3] = p.bounds.maxY.toDouble()
                    ids[next++ * 2] = -i - 1
                }
            }
            if (VulkanNative.buildRoot(bounds, ids, treeBounds, links))
                return Tree(bounds, ids, treeBounds, links)
        }
        tiles.forEachLineTile { id, _, _, left, bottom, right, top ->
            val dx = margin(left, right, scene.rootMatrix[6])
            val dy = margin(bottom, top, scene.rootMatrix[7])
            entries.add(Entry(doubleArrayOf(
                left - dx, bottom - dy, right + dx, top + dy,
            ), id, 0))
        }
        scene.blocks.placements.forEachIndexed { i, p ->
            if (p.flags and 1 != 0)
                entries.add(
                    Entry(
                        doubleArrayOf(
                            p.bounds.minX.toDouble(),
                            p.bounds.minY.toDouble(),
                            p.bounds.maxX.toDouble(),
                            p.bounds.maxY.toDouble(),
                        ),
                        -i - 1,
                        0,
                    )
                )
        }
        return Tree(entries)
    }

    private fun chunks(
        buffer: ByteBuffer,
        first: Int,
        end: Int,
        stride: Int,
        matrix: FloatArray?,
    ): MutableList<Entry> {
        val entries = mutableListOf<Entry>()
        for (start in first until end step 64) {
            val stop = min(start + 64, end)
            val box =
                doubleArrayOf(
                    Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY,
                    Double.NEGATIVE_INFINITY,
                )
            for (v in start until stop) {
                val compact = scene.compactLines && buffer === scene.vertices
                val pair = if (compact) scene.lineOffset(v, ink = true) else v * stride
                val at = if (compact) scene.lineOffset(v) else pair
                val flag = buffer.get(pair + 11).toInt() and 6
                if (flag == 4) continue
                val px = buffer.getFloat(at).toDouble()
                val py = buffer.getFloat(if (compact) scene.lineOffset(v, axis = 1) else at + 4).toDouble()
                val x = if (matrix == null) px else matrix[0] * px + matrix[3] * py + matrix[6]
                val y = if (matrix == null) py else matrix[1] * px + matrix[4] * py + matrix[7]
                box[0] = min(box[0], x)
                box[1] = min(box[1], y)
                box[2] = max(box[2], x)
                box[3] = max(box[3], y)
            }
            if (box[0].isFinite()) entries.add(Entry(box, start, stop))
        }
        return entries
    }

    /** Selection is distance-ordered, not truncated by file order or unrelated vertices. */
    fun query(
        p: MeasurePoint,
        radius: Double,
        limit: Int = 96,
        modelOnly: Boolean = false,
    ): List<DoubleArray> {
        if (limit <= 0) return emptyList()
        // Cache bounds independently of layers. Both selectors use the same
        // visibility snapshot for this query, before limiting the candidate heap.
        val visibility = scene.gpuLayers?.takeUnless { it.allVisible }?.visibility
        class Candidate(var distance: Double, val segment: DoubleArray)
        val selected = PriorityQueue<Candidate> { a, b -> b.distance.compareTo(a.distance) }
        // Keep add-then-poll ordering for exact distance ties. Recycle only
        // the removed entry, never modify an object still in the heap.
        var spare: Candidate? = null
        val box = doubleArrayOf(p.x - radius, p.y - radius, p.x + radius, p.y + radius)
        // Preserve the original inverse-transform aperture even for nearly
        // singular block placements. Prune only in world space.
        val aperture = box.copyOf()
        // Once full, the heap can only accept closer candidates. Tighten the
        // world-space search after each chunk without changing traversal order.
        var extent = radius
        val guard = 32.0 * Math.ulp(maxOf(1.0, abs(p.x), abs(p.y), radius))
        val scratch = DoubleArray(32 * 6)
        fun offer(d: Double, x: Double, y: Double, u: Double, w: Double, type: Double) {
            if (d > radius * radius || (selected.size >= limit && d >= selected.element().distance)) return
            val item = spare ?: Candidate(d, DoubleArray(5))
            item.distance = d
            item.segment[0] = x
            item.segment[1] = y
            item.segment[2] = u
            item.segment[3] = w
            item.segment[4] = type
            selected.add(item)
            spare = if (selected.size > limit) selected.poll() else null
        }
        fun visible(buffer: ByteBuffer, at: Int, mask: ByteBuffer): Boolean {
            // RGB is stored in display order, independently of the XY float byte order.
            val material = ((buffer.get(at + 8).toInt() and 255) shl 16) or
                ((buffer.get(at + 9).toInt() and 255) shl 8) or (buffer.get(at + 10).toInt() and 255)
            return material < mask.limit() && mask.get(material).toInt() != 0
        }
        fun managed(buffer: ByteBuffer, stride: Int, entry: Entry, m: FloatArray) {
            for (v in entry.first until entry.end step 2) {
                val compact = scene.compactLines && buffer === scene.vertices
                val a = if (compact) scene.lineOffset(v) else v * stride
                val b = if (compact) scene.lineOffset(v + 1) else a + stride
                val material = if (compact) scene.lineOffset(v, ink = true) else a
                val alpha = buffer.get(material + 11).toInt() and 255
                val flags = alpha and 6
                if (flags == 4 || (modelOnly && flags == 2))
                    continue
                if (visibility != null && (!visible(buffer, material, visibility) || (!compact && !visible(buffer, b, visibility)))) continue
                val px = buffer.getFloat(a).toDouble()
                val py = buffer.getFloat(if (compact) scene.lineOffset(v, axis = 1) else a + 4).toDouble()
                val ux = buffer.getFloat(b).toDouble()
                val uy = buffer.getFloat(if (compact) scene.lineOffset(v + 1, axis = 1) else b + 4).toDouble()
                val x = m[0] * px + m[3] * py + m[6]
                val y = m[1] * px + m[4] * py + m[7]
                val u = m[0] * ux + m[3] * uy + m[6]
                val w = m[1] * ux + m[4] * uy + m[7]
                val dx = u - x
                val dy = w - y
                val length = dx * dx + dy * dy
                if (length <= 1e-24) continue
                val t = (((p.x - x) * dx + (p.y - y) * dy) / length).coerceIn(0.0, 1.0)
                val d = (x + t * dx - p.x).pow(2) + (y + t * dy - p.y).pow(2)
                // Match native pick_tile::scan. Type 2 is an analytic curve chord.
                val type = when (flags) {
                    2 -> 1.0
                    0 -> if (alpha >= 56) 2.0 else 0.0
                    else -> 0.0
                }
                offer(d, x, y, u, w, type)
            }
        }
        fun tighten(distance: Double) {
            val bound = sqrt(distance) + guard
            if (bound < extent) {
                extent = bound
                box[0] = p.x - bound
                box[1] = p.y - bound
                box[2] = p.x + bound
                box[3] = p.y + bound
            }
        }
        fun collect(buffer: ByteBuffer, stride: Int, entry: Entry, m: FloatArray) {
            val compact = scene.compactLines && buffer === scene.vertices
            val count = if (nativeAvailable && stride == 12 && buffer.isDirect &&
                buffer.order() == java.nio.ByteOrder.LITTLE_ENDIAN && entry.end <= (if (compact) scene.lineVertexCount else buffer.limit() / 12)) {
                try {
                    VulkanNative.pickChunk(buffer, entry.first, entry.end - entry.first, m, p.x, p.y,
                        if (selected.size == limit) selected.element().distance else radius * radius,
                        modelOnly, scratch, visibility, compact)
                } catch (_: LinkageError) {
                    nativeAvailable = false
                    -1
                }
            } else -1
            if (count < 0) managed(buffer, stride, entry, m)
            else for (i in 0 until count * 6 step 6)
                offer(scratch[i], scratch[i + 1], scratch[i + 2], scratch[i + 3], scratch[i + 4], scratch[i + 5])
            if (selected.size == limit) tighten(selected.element().distance)
        }
        // Accumulate leading detail tiles in one query-local heap. Switch once,
        // in traversal order, at the first placement or unsupported format.
        var batch = limit == 96 && nativeAvailable && radius.isFinite() && radius > 0
        var state: DoubleArray? = null
        var used = 0
        fun drain() {
            batch = false
            val rows = state ?: return
            for (i in 0 until used * 6 step 6)
                offer(rows[i], rows[i + 1], rows[i + 2], rows[i + 3], rows[i + 4], rows[i + 5])
            state = null
        }
        root.query(box) visit@ { entry ->
            val tree = if (entry.first >= 0) detail(entry.first) else null
            if (batch && tree is FlatTile) {
                val values = state ?: DoubleArray(96 * 6).also { state = it }
                val n = try {
                    VulkanNative.pickBatch(scene.vertices, tree.tile.first, tree.tile.count,
                        scene.rootMatrix, tree.rows, p.x, p.y, radius, guard, modelOnly, values, used, visibility, scene.compactLines)
                } catch (_: LinkageError) {
                    nativeAvailable = false
                    -1
                }
                if (n >= 0) {
                    used = n
                    if (used == limit) tighten(values[0])
                    return@visit
                }
            }
            if (batch) drain()
            if (tree != null) {
                tree.query(box) {
                    collect(scene.vertices, scene.stride, it, scene.rootMatrix)
                }
            } else {
                val instance = scene.blocks.placements[-entry.first - 1]
                val m = instance.matrix
                val det = m[0].toDouble() * m[4] - m[3].toDouble() * m[1]
                if (abs(det) > 1e-30) {
                    val local =
                        doubleArrayOf(
                            Double.POSITIVE_INFINITY,
                            Double.POSITIVE_INFINITY,
                            Double.NEGATIVE_INFINITY,
                            Double.NEGATIVE_INFINITY,
                        )
                    for (x in doubleArrayOf(aperture[0], aperture[2])) for (y in
                        doubleArrayOf(aperture[1], aperture[3])) {
                        val px = x - m[6]
                        val py = y - m[7]
                        val u = (m[4] * px - m[3] * py) / det
                        val v = (-m[1] * px + m[0] * py) / det
                        local[0] = min(local[0], u)
                        local[1] = min(local[1], v)
                        local[2] = max(local[2], u)
                        local[3] = max(local[3], v)
                    }
                    meshes[instance.mesh].value.query(local) {
                        collect(scene.blocks.meshes[instance.mesh], 12, it, m)
                    }
                } else {
                    // Degenerate transforms may still produce a valid projected line.
                    meshes[instance.mesh].value.all { part ->
                        collect(scene.blocks.meshes[instance.mesh], 12, part, m)
                    }
                }
            }
        }
        if (batch) drain()
        return selected.toList().sortedBy { it.distance }.map { it.segment }
    }
}
