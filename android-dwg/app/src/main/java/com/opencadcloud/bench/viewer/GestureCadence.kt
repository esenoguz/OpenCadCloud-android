package com.opencadcloud.bench

/** Use display ticks only during sustained input faster than the surface. */
internal class GestureCadence {
    private var last = 0L
    private var score = 0

    fun paced(now: Long, frameMs: Float): Boolean {
        val delta = now - last
        val frame = (frameMs * 1_000_000).toLong()
        score = when {
            last == 0L || delta <= 0 || delta >= frame * 2 -> 0
            delta < frame * 3 / 4 -> minOf(4, score + 1)
            else -> maxOf(0, score - 1)
        }
        last = now
        return score >= 2
    }

    // Account for queue wakeup, acquisition and submission from the previous
    // acquire start. Cap extra headroom on slower displays and scale at 90/120 Hz.
    fun deadline(lastAcquireMs: Long, frameMs: Float): Long {
        val headroom = minOf(3f, frameMs * .15f)
        return lastAcquireMs + (frameMs * .8f - headroom).toLong().coerceAtLeast(1L)
    }

    fun reset() {
        score = 0
        last = 0
    }
}
