package com.opencadcloud.bench

import kotlin.math.abs
import kotlin.math.max

/** Presentation only. Never feed a filtered coordinate back into Viewport. */
internal fun navigationSample(previous: DrawingTransform?, target: DrawingTransform): DrawingTransform {
    if (previous == null || previous.width != target.width || previous.height != target.height ||
        previous.rotation != target.rotation)
        return target
    // Interpolate the affine map as a whole, preserving a stationary pinch pivot.
    // Bound lag even at high magnification or on a delayed input burst.
    val ratio = previous.zoom.toDouble() / target.zoom
    val dx = abs(previous.panX - target.panX * ratio)
    val dy = abs(previous.panY - target.panY * ratio)
    val shift = max((dx + abs(1 - ratio)) * target.width, (dy + abs(1 - ratio)) * target.height) / 2
    if (!shift.isFinite() || shift < 2) return target
    val lag = minOf(.22, 8 / shift)
    fun mix(from: Float, to: Float) = (to + (from.toDouble() - to) * lag).toFloat()
    return target.copy(zoom = mix(previous.zoom, target.zoom),
        panX = mix(previous.panX, target.panX), panY = mix(previous.panY, target.panY))
}
