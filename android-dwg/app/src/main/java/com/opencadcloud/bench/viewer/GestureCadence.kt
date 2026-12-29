package com.opencadcloud.bench

/** Use display ticks only during sustained input faster than the surface. */
internal class GestureCadence {
    private var last = 0L
    private var score = 0
    private var pressure = 0
    private var lastSubmission = 0L
    private var recoveryFrames = 0
    val waitForVsync get() = recoveryFrames == 0

    // A callback can arrive on time even when a whole refresh was skipped.
    // Fall back to acquisition-based pacing until delivery stabilizes.
    fun submitted(nowMs: Long, frameMs: Float) {
        val previous = lastSubmission
        lastSubmission = nowMs
        if (last == 0L || previous == 0L) return
        val gap = nowMs - previous
        if (gap > frameMs * 1.5f && gap < frameMs * 4f) recoveryFrames = 24
        else if (recoveryFrames > 0) recoveryFrames--
    }
    private var lastDx = 0f
    private var lastDy = 0f

    // A late wakeup or expensive acquisition consumes the next frame's margin.
    // Recover gradually so one quick frame cannot hide sustained contention.
    fun observe(elapsedMs: Long, frameMs: Float) {
        pressure = if (elapsedMs > frameMs * .32f) minOf(8, pressure + 3)
        else maxOf(0, pressure - 1)
    }

    fun watchdog(lastAcquireMs: Long, frameMs: Float): Long {
        if (!waitForVsync || pressure >= 3) return deadline(lastAcquireMs, frameMs)
        return lastAcquireMs + (frameMs * 1.15f).toLong()
    }

    fun smooth(dx: Float, dy: Float): Boolean {
        val reversed = dx * lastDx + dy * lastDy < 0f
        if (dx != 0f || dy != 0f) {
            lastDx = dx
            lastDy = dy
        }
        return !reversed && (!waitForVsync || pressure < 3)
    }

    fun paced(now: Long, frameMs: Float): Boolean {
        val delta = now - last
        val frame = (frameMs * 1_000_000).toLong()
        // A gap inside a fast stream indicates batching. Posting a display
        // callback after a batched delivery risks missing another refresh.
        if (score >= 2 && delta >= frame * 4 / 5) recoveryFrames = 24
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
        lastSubmission = 0L
        recoveryFrames = 0
        pressure = 0
        lastDx = 0f
        lastDy = 0f
        score = 0
        last = 0
    }
}
