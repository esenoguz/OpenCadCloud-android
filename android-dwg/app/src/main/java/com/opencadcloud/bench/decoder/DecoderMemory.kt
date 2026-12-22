package com.opencadcloud.bench
/** Usage budget, not reservation. Account for our consumption to avoid a moving target. */
object DecoderMemory {
    private const val MB = 1024L * 1024

    /** Leave headroom for transient native/JNI allocations before the safety stop. */
    fun readerBytes(budgetMb: Int): Long = budgetMb.toLong().coerceAtLeast(0) * MB * 4 / 5

    fun ramFirstBudgetMb(
        total: Long,
        available: Long,
        threshold: Long,
        baseline: Long,
        baselineAnon: Long,
        residentAnon: Long,
        lowRam: Boolean,
    ): Int =
        budgetMb(
            total,
            available,
            threshold,
            baseline,
            baseline + (residentAnon - baselineAnon).coerceAtLeast(0),
            lowRam,
        )

    fun budgetMb(
        total: Long,
        available: Long,
        threshold: Long,
        baseline: Long,
        used: Long,
        lowRam: Boolean,
    ): Int {
        val reserve = maxOf(512 * MB, threshold.coerceAtLeast(0) * 2)
        val base = baseline.coerceAtLeast(0)
        val consumed = (used - base).coerceAtLeast(0)
        // Reconstruct the pool before decoding: allocating RAM must not expand the budget.
        val pool = (available.coerceAtLeast(0) + consumed - reserve).coerceAtLeast(0)
        // Use the reconstructed pool so the reader does not ratchet its own limit down.
        // Ramp from 60% at 25% headroom to 85% at 75%, preserving low-RAM protection.
        val headroom = pool.toDouble() / total.coerceAtLeast(1)
        val fraction = if (lowRam || total < 3500 * MB) .45
            else (.60 + (headroom - .25) * .5).coerceIn(.60, .85)
        return ((base + pool * fraction) / MB).toLong().coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    fun gpuBytes(total: Long, available: Long, threshold: Long): Long {
        val reserve = maxOf(512 * MB, threshold * 2)
        val usable = (available - reserve).coerceAtLeast(0)
        // Never allocate into the reserve, including when available memory is very low.
        return minOf(total / 5, usable / 2, 768 * MB)
    }

    /** Allow mapped vertices, driver upload and GPU copy, plus snap/index workspace. */
    fun sceneBytes(total: Long, available: Long, threshold: Long, lowRam: Boolean): Long {
        val usable = budgetMb(total, available, threshold, 0, 0, lowRam).toLong() * MB
        return ((usable - 32 * MB).coerceAtLeast(0) / 3).coerceAtMost(Int.MAX_VALUE.toLong() - 8)
    }
}
