package com.opencadcloud.bench

/** Ordered range tree: prune only disjoint bounds, never reorder paint commands. */
class FillVisibility(commands: List<FillCommand>, blocks: BlockMeshes) {
    private val size = commands.size
    private val leaves = (size + 63) / 64
    private val base = generateSequence(1) { it * 2 }.first { it >= maxOf(1, leaves) }
    private val l = FloatArray(base * 2) { Float.POSITIVE_INFINITY }
    private val b = FloatArray(base * 2) { Float.POSITIVE_INFINITY }
    private val r = FloatArray(base * 2) { Float.NEGATIVE_INFINITY }
    private val t = FloatArray(base * 2) { Float.NEGATIVE_INFINITY }

    init {
        commands.forEachIndexed { i, c ->
            val box = if (c.instance < 0) c.tile else blocks.placements[c.instance].bounds
            val n = base + i / 64
            l[n] = minOf(l[n], box.minX)
            b[n] = minOf(b[n], box.minY)
            r[n] = maxOf(r[n], box.maxX)
            t[n] = maxOf(t[n], box.maxY)
        }
        for (n in base - 1 downTo 1) {
            l[n] = minOf(l[n * 2], l[n * 2 + 1])
            b[n] = minOf(b[n * 2], b[n * 2 + 1])
            r[n] = maxOf(r[n * 2], r[n * 2 + 1])
            t[n] = maxOf(t[n * 2], t[n * 2 + 1])
        }
    }

    fun visit(left: Float, bottom: Float, right: Float, top: Float, emit: (Int) -> Unit) {
        fun walk(n: Int) {
            if (r[n] < left || l[n] > right || t[n] < bottom || b[n] > top) return
            if (n >= base) {
                val start = (n - base) * 64
                for (i in start until minOf(size, start + 64)) emit(i)
            } else {
                walk(n * 2)
                walk(n * 2 + 1)
            }
        }
        if (size > 0) walk(1)
    }
}
