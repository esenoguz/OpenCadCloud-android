package com.opencadcloud.bench

import kotlin.math.abs

/** Track the initial two-finger span until Android takes over scaling. */
internal class PinchStart(private val threshold: Float) {
    private var span = 0f
    private var active = false
    private var x = 0f
    private var y = 0f

    fun reset() {
        span = 0f
        active = false
    }

    fun update(
        next: Float,
        cx: Float,
        cy: Float,
        transform: (Float, Float, Double, Float, Float) -> Unit,
    ) {
        // Never amplify noise from fingers touching or crossing.
        if (!next.isFinite() || next < threshold * 8) {
            reset()
            return
        }
        if (span > 0f) {
            if (!active && abs(next - span) < threshold) return
            active = true
            transform(cx - x, cy - y, next.toDouble() / span, x, y)
        }
        span = next
        x = cx
        y = cy
    }
}
