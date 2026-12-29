package com.opencadcloud.bench

/** Immutable broad phase. Results retain original painter order, including touching bounds. */
internal class OrderedBoundsIndex(private val boxes: List<FrameCoverage>) {
    private data class Node(val box: FrameCoverage, val ids: IntArray?, val a: Node?, val b: Node?)

    private fun build(ids: List<Int>): Node? {
        if (ids.isEmpty()) return null
        val box = ids.map { boxes[it] }.reduce(FrameCoverage::union)
        if (ids.size <= 32) return Node(box, ids.toIntArray(), null, null)
        val x = box.width >= box.height
        val sorted =
            ids.sortedBy {
                if (x) boxes[it].left + boxes[it].right else boxes[it].bottom + boxes[it].top
            }
        val middle = sorted.size / 2
        return Node(
            box,
            null,
            build(sorted.subList(0, middle)),
            build(sorted.subList(middle, sorted.size)),
        )
    }

    // Vulkan prepares every packet once and culls on the GPU. Sorting a
    // spatial tree for a query covering every bound only to sort the same
    // indices back into painter order wastes the initial frame.
    private val tree = lazy { build(boxes.indices.toList()) }

    fun query(view: FrameCoverage): List<Int> {
        if (!tree.isInitialized() && boxes.all { view.contains(it) }) return boxes.indices.toList()
        val result = ArrayList<Int>()
        fun visit(node: Node?) {
            if (node == null || !node.box.intersects(view)) return
            if (node.ids != null) {
                for (id in node.ids) if (boxes[id].intersects(view)) result.add(id)
            } else {
                visit(node.a)
                visit(node.b)
            }
        }
        visit(tree.value)
        result.sort()
        return result
    }
}
