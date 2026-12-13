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

    fun reset() {
        score = 0
        last = 0
    }
}
