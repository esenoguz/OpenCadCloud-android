package com.opencadcloud.bench
/** Usage budget, not reservation. Account for our consumption to avoid a moving target. */
object DecoderMemory {
    private const val MB = 1024L * 1024

    const val SMALL_EXTERNAL_BYTES = 512L * 1024
    const val EXTERNAL_IMPORT_BYTES = 2L * MB
    const val EXTERNAL_EDIT_BYTES = 4L * MB
    const val EXTERNAL_VIEW_BYTES = 8L * MB
    val blockFileRange = 64L..Long.MAX_VALUE

    fun indexedLegacy(signature: String, size: Long) =
        (signature == "AC1015" || signature == "AC1018" || signature == "AC1021") &&
            size > EXTERNAL_EDIT_BYTES

    // Small drawings can require indexed decoding too. Match the displayed
    // scene for these files and preserve descriptor writes above 4 MiB.
    fun blockEdit(bytes: Long, indexedScene: Boolean) =
        bytes in blockFileRange && (indexedScene || bytes > EXTERNAL_EDIT_BYTES)

    // Large external imports build a full document before the native scene.
    // Keep 192 MiB of unused reader budget for decoded records and packet copies.
    fun allowLargeImport(budgetMb: Int, used: Long, lowMemory: Boolean, viewOnly: Boolean = false): Boolean {
        val reserve = if (viewOnly) 320 * MB else 192 * MB
        return !lowMemory && used > 0 && readerBytes(budgetMb) - used >= reserve
    }

    // Source and donor sections coexist during a preserving write. Require
    // an extra 64 MiB beyond the normal import allowance in the isolated service.
    fun allowLargeEdit(budgetBytes: Long, used: Long, lowMemory: Boolean, bytes: Long = 0, indexedScene: Boolean = false): Boolean {
        val reserve = when {
            indexedScene || bytes > EXTERNAL_EDIT_BYTES -> 1536 * MB
            bytes > EXTERNAL_IMPORT_BYTES -> 384 * MB
            else -> 256 * MB
        }
        if (lowMemory || used <= 0 || budgetBytes <= 0 || bytes < 0) return false
        val available = budgetBytes / 5 * 4 - used
        // Indexed edits can hold source, rewritten output and verification copies.
        return available >= reserve && bytes <= available / 6
    }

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

    fun gpuBytes(total: Long, available: Long, threshold: Long, uploadBytes: Long = 0): Long {
        val reserve = maxOf(512 * MB, threshold * 2)
        val usable = (available - reserve).coerceAtLeast(0)
        // Never allocate into the reserve, including when available memory is very low.
        // Large static meshes can exceed the normal streaming allowance even
        // for one level. Grow only for the measured upload, leaving headroom
        // for swapchain, draw metadata and alignment. Keep both RAM guards.
        val ceiling = if (total >= 8 * 1024 * MB && uploadBytes > 640 * MB)
            uploadBytes.coerceAtMost(1536 * MB) + 192 * MB
        else 768 * MB
        return minOf(total / 5, usable / 2, ceiling)
    }

    /** Allow mapped vertices, driver upload and GPU copy, plus snap/index workspace. */
    fun sceneBytes(total: Long, available: Long, threshold: Long, lowRam: Boolean): Long {
        val usable = budgetMb(total, available, threshold, 0, 0, lowRam).toLong() * MB
        return ((usable - 32 * MB).coerceAtLeast(0) / 3).coerceAtMost(Int.MAX_VALUE.toLong() - 8)
    }
}
