package com.opencadcloud.bench

/** Renderer-thread camera. Anchors are in normalized device coordinates. */
class Viewport {
    var zoom = .85f
        private set

    var x = 0f
        private set

    var y = 0f
        private set

    fun fit() {
        zoom = .85f
        x = 0f
        y = 0f
    }

    fun pan(dx: Float, dy: Float) {
        x += dx
        y += dy
    }

    fun set(zoom: Float, x: Float, y: Float) {
        if (!zoom.isFinite() || zoom <= 0f || !x.isFinite() || !y.isFinite()) return
        this.zoom = zoom.coerceAtMost(20000f)
        this.x = x
        this.y = y
    }

    fun scale(factor: Float, anchorX: Float, anchorY: Float) {
        if (!factor.isFinite() || factor <= 0f) return
        val next = (zoom * factor).coerceAtMost(20000f)
        if (next <= 0f || !anchorX.isFinite() || !anchorY.isFinite()) return
        val ratio = next / zoom
        x = anchorX - (anchorX - x) * ratio
        y = anchorY - (anchorY - y) * ratio
        zoom = next
    }
}
