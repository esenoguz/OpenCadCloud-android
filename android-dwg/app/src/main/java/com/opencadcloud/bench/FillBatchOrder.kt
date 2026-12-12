package com.opencadcloud.bench

/**
 * Reorder only pairwise-disjoint shared fills. Intersections and normal fills are painter-order
 * barriers; no primitive or placement is removed.
 */
object FillBatchOrder {
    fun reorder(commands: List<FillCommand>, blocks: BlockMeshes): List<FillCommand> {
        val result = ArrayList<FillCommand>(commands.size)
        val window = ArrayList<FillCommand>(512)
        fun flush() {
            if (window.isEmpty()) return
            val groups = LinkedHashMap<Int, MutableList<FillCommand>>()
            for (c in window) groups
                .getOrPut(blocks.placements[c.instance].mesh) { ArrayList() }
                .add(c)
            for (group in groups.values) result.addAll(group)
            window.clear()
        }
        for (c in commands) {
            if (c.instance < 0) {
                flush()
                result.add(c)
                continue
            }
            val box = blocks.placements[c.instance].bounds
            if (
                window.size >= 512 ||
                    window.any {
                        val other = blocks.placements[it.instance].bounds
                        box.intersects(other.minX, other.minY, other.maxX, other.maxY)
                    }
            )
                flush()
            window.add(c)
        }
        flush()
        return result
    }
}
