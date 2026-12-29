package com.opencadcloud.bench

/**
 * Reorder only pairwise-disjoint shared fills. Intersections and normal fills are painter-order
 * barriers. No primitive or placement is removed.
 */
object FillBatchOrder {
    private const val WINDOW = 512

    fun reorder(commands: List<FillCommand>, blocks: BlockMeshes): List<FillCommand> {
        val result = ArrayList<FillCommand>(commands.size)
        val window = ArrayList<FillCommand>(minOf(WINDOW, commands.size))
        val bounds = FloatArray(WINDOW * 4)
        val groups = LinkedHashMap<Int, MutableList<FillCommand>>()
        fun flush() {
            if (window.size <= 2) {
                for (command in window) result.add(command)
            } else {
                for (c in window) groups
                    .getOrPut(blocks.placements[c.instance].mesh) { ArrayList() }
                    .add(c)
                for (group in groups.values) result.addAll(group)
                groups.clear()
            }
            window.clear()
        }
        for (c in commands) {
            if (c.instance < 0) {
                flush()
                result.add(c)
                continue
            }
            val box = blocks.placements[c.instance].bounds
            if (window.size == WINDOW || overlaps(bounds, window.size, box)) flush()
            val offset = window.size * 4
            bounds[offset] = box.minX
            bounds[offset + 1] = box.minY
            bounds[offset + 2] = box.maxX
            bounds[offset + 3] = box.maxY
            window.add(c)
        }
        flush()
        return result
    }

    // Search the newest placements first. This only determines whether to
    // flush. Painter order still comes from the original command window.
    private fun overlaps(bounds: FloatArray, size: Int, box: RenderTile): Boolean {
        var i = size * 4
        while (i > 0) {
            i -= 4
            if (box.intersects(bounds[i], bounds[i + 1], bounds[i + 2], bounds[i + 3])) return true
        }
        return false
    }
}
