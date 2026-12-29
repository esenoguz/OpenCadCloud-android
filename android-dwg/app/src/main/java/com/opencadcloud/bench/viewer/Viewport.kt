package com.opencadcloud.bench

/** Keep accumulated transforms in doubles. Round only for the renderer. */
class Viewport {
    private var magnification = .85f.toDouble()
    private var centerX = 0.0
    private var centerY = 0.0
    val zoom get() = magnification.toFloat()
    val x get() = centerX.toFloat()
    val y get() = centerY.toFloat()

    fun fit() = set(.85f, 0f, 0f)

    fun pan(dx: Float, dy: Float) = pan(dx.toDouble(), dy.toDouble())

    fun pan(dx: Double, dy: Double) {
        centerX += dx
        centerY += dy
    }

    fun set(zoom: Float, x: Float, y: Float) {
        if (!zoom.isFinite() || zoom <= 0f || !x.isFinite() || !y.isFinite()) return
        magnification = zoom.coerceAtMost(20000f).toDouble()
        centerX = x.toDouble()
        centerY = y.toDouble()
    }

    fun scale(factor: Float, anchorX: Float, anchorY: Float) = scale(factor.toDouble(), anchorX, anchorY)

    fun scale(factor: Double, anchorX: Float, anchorY: Float) {
        if (factor == 1.0 || !factor.isFinite() || factor <= 0.0) return
        val next = (magnification * factor).coerceAtMost(20000.0)
        if (next.toFloat() <= 0f || !anchorX.isFinite() || !anchorY.isFinite()) return
        val ratio = next / magnification
        centerX = anchorX - (anchorX - centerX) * ratio
        centerY = anchorY - (anchorY - centerY) * ratio
        magnification = next
    }
}
