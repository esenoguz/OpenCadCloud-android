package com.opencadcloud.bench

// Group adjacent entries without sorting or duplicating vertices. A group
// covers every segment of its entries, including closing edges and dimensions.
// Two levels cost about 2.13 bytes per entry and retain the original tie order.
internal class IndexedDrafts(private val items: List<DraftEntry>) : AbstractList<DraftEntry>() {
    override val size get() = items.size
    override fun get(index: Int) = items[index]

    private class Bounds(count: Int) {
        val data = DoubleArray(count * 4) { if (it % 4 < 2) Double.POSITIVE_INFINITY else Double.NEGATIVE_INFINITY }

        fun include(group: Int, x: Double, y: Double) {
            val i = group * 4
            data[i] = minOf(data[i], x)
            data[i + 1] = minOf(data[i + 1], y)
            data[i + 2] = maxOf(data[i + 2], x)
            data[i + 3] = maxOf(data[i + 3], y)
        }

        fun outside(group: Int, t: DrawingTransform, l: Double, r: Double, top: Double, bottom: Double): Boolean {
            val i = group * 4
            // Use exactly the same screen transform as the segment test.
            return t.outside(data[i], data[i + 1], data[i + 2], data[i + 3], l, r, top, bottom)
        }
    }

    private val groups = (size + 15) / 16
    private val fine = Bounds(groups)
    private val coarse = Bounds((groups + 15) / 16)

    init {
        items.forEachIndexed { index, entry ->
            val group = index / 16
            val command = entry.command
            for (point in command.points) fine.include(group, point.x, point.y)
            if (command.dimension) {
                val (a, b) = command.dimensionEnds()
                fine.include(group, a.x, a.y)
                fine.include(group, b.x, b.y)
            }
        }
        for (g in 0 until groups) {
            val i = g * 4
            coarse.include(g / 16, fine.data[i], fine.data[i + 1])
            coarse.include(g / 16, fine.data[i + 2], fine.data[i + 3])
        }
    }

    fun visit(t: DrawingTransform, l: Double, r: Double, top: Double, bottom: Double, accept: (DraftEntry) -> Unit) {
        for (start in 0 until groups step 16) {
            if (coarse.outside(start / 16, t, l, r, top, bottom)) continue
            for (g in start until minOf(start + 16, groups)) {
                if (fine.outside(g, t, l, r, top, bottom)) continue
                for (i in g * 16 until minOf((g + 1) * 16, size)) accept(items[i])
            }
        }
    }
}
