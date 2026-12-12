package com.opencadcloud.bench

/** Camera stored in original DWG coordinates; scene extents may change after editing. */
internal data class DrawingViewport(val x: Double, val y: Double, val unitsPerZoom: Double) {
    fun restore(
        originX: Double,
        originY: Double,
        modelScale: Double,
    ): Triple<Double, Double, Float>? {
        if (
            !modelScale.isFinite() ||
                modelScale <= 0 ||
                !unitsPerZoom.isFinite() ||
                unitsPerZoom <= 0
        )
            return null
        val cx = (x - originX) / modelScale
        val cy = (y - originY) / modelScale
        val zoom = (modelScale / unitsPerZoom).toFloat()
        return if (cx.isFinite() && cy.isFinite() && zoom.isFinite() && zoom > 0)
            Triple(cx, cy, zoom)
        else null
    }

    companion object {
        fun capture(
            t: DrawingTransform,
            originX: Double,
            originY: Double,
            modelScale: Double,
        ): DrawingViewport? {
            if (
                t.width <= 1 ||
                    t.height <= 1 ||
                    !modelScale.isFinite() ||
                    modelScale <= 0 ||
                    t.zoom <= 0 ||
                    !originX.isFinite() ||
                    !originY.isFinite()
            )
                return null
            val center = t.model(t.width / 2f, t.height / 2f)
            return DrawingViewport(
                originX + center.x * modelScale,
                originY + center.y * modelScale,
                modelScale / t.zoom,
            )
        }
    }
}
