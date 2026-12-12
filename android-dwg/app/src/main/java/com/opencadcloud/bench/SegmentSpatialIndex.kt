package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.math.*

/** Two-level immutable BVH. Mesh coordinates are indexed once, never expanded per placement. */
internal class SegmentSpatialIndex(private val scene: RenderScene) {
    private class Entry(val box: DoubleArray, val first: Int, val end: Int)

    private class Node(
        val box: DoubleArray,
        val from: Int,
        val until: Int,
        val left: Node?,
        val right: Node?,
    )

    private class Tree(entries: MutableList<Entry>) {
        private val boxes: DoubleArray
        private val ranges: IntArray
        private val nodeBoxes: DoubleArray
        private val nodes: IntArray

        init {
            fun build(from: Int, until: Int): Node? {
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
                entries.subList(from, until).sortWith(compareBy { it.box[axis] + it.box[axis + 2] })
                val mid = (from + until) / 2
                return Node(box, from, until, build(from, mid), build(mid, until))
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

        fun all(visit: (Entry) -> Unit) {
            for (i in ranges.indices step 2) visit(Entry(EMPTY, ranges[i], ranges[i + 1]))
        }

        fun query(box: DoubleArray, visit: (Entry) -> Unit) {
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

    private val meshes =
        scene.blocks.meshes.map { buffer -> Tree(chunks(buffer, 0, buffer.limit() / 12, 12, null)) }
    private val root: Tree

    init {
        val entries = mutableListOf<Entry>()
        for (tile in scene.levels.lastOrNull { it.isNotEmpty() }.orEmpty()) entries.addAll(
            chunks(
                scene.vertices,
                tile.first,
                tile.first + tile.count,
                scene.stride,
                scene.rootMatrix,
            )
        )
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
        root = Tree(entries)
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
                val at = v * stride
                val flag = buffer.get(at + 11).toInt() and 255
                if (flag == 252 || flag == 253) continue
                val px = buffer.getFloat(at).toDouble()
                val py = buffer.getFloat(at + 4).toDouble()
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
        data class Candidate(val distance: Double, val segment: DoubleArray)
        val selected = PriorityQueue<Candidate>(compareByDescending { it.distance })
        val box = doubleArrayOf(p.x - radius, p.y - radius, p.x + radius, p.y + radius)
        fun collect(buffer: ByteBuffer, stride: Int, entry: Entry, m: FloatArray) {
            for (v in entry.first until entry.end step 2) {
                val a = v * stride
                val b = (v + 1) * stride
                val flags = buffer.get(a + 11).toInt() and 255
                if (flags == 252 || flags == 253 || (modelOnly && (flags == 250 || flags == 251)))
                    continue
                val px = buffer.getFloat(a).toDouble()
                val py = buffer.getFloat(a + 4).toDouble()
                val ux = buffer.getFloat(b).toDouble()
                val uy = buffer.getFloat(b + 4).toDouble()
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
                if (
                    d > radius * radius || (selected.size >= limit && d >= selected.peek().distance)
                )
                    continue
                selected.add(
                    Candidate(
                        d,
                        doubleArrayOf(x, y, u, w, if (flags == 250 || flags == 251) 1.0 else 0.0),
                    )
                )
                if (selected.size > limit) selected.poll()
            }
        }
        root.query(box) { entry ->
            if (entry.first >= 0) collect(scene.vertices, scene.stride, entry, scene.rootMatrix)
            else {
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
                    for (x in doubleArrayOf(box[0], box[2])) for (y in
                        doubleArrayOf(box[1], box[3])) {
                        val px = x - m[6]
                        val py = y - m[7]
                        val u = (m[4] * px - m[3] * py) / det
                        val v = (-m[1] * px + m[0] * py) / det
                        local[0] = min(local[0], u)
                        local[1] = min(local[1], v)
                        local[2] = max(local[2], u)
                        local[3] = max(local[3], v)
                    }
                    meshes[instance.mesh].query(local) {
                        collect(scene.blocks.meshes[instance.mesh], 12, it, m)
                    }
                } else {
                    // Degenerate transforms may still produce a valid projected line.
                    meshes[instance.mesh].all { part ->
                        collect(scene.blocks.meshes[instance.mesh], 12, part, m)
                    }
                }
            }
        }
        return selected.toList().sortedBy { it.distance }.map { it.segment }
    }
}
