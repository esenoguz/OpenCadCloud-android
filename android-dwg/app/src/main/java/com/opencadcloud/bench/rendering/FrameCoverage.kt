package com.opencadcloud.bench

/** Conservative world-space coverage: never show a cached frame with missing regions. */
internal data class FrameCoverage(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
) {
    fun contains(other: FrameCoverage) =
        other.left >= left && other.bottom >= bottom && other.right <= right && other.top <= top

    fun intersects(other: FrameCoverage) =
        right >= other.left && left <= other.right && top >= other.bottom && bottom <= other.top

    fun intersection(other: FrameCoverage): FrameCoverage? {
        val l = maxOf(left, other.left)
        val b = maxOf(bottom, other.bottom)
        val r = minOf(right, other.right)
        val t = minOf(top, other.top)
        return if (r > l && t > b) FrameCoverage(l, b, r, t) else null
    }

    /** Disjoint remainder: every uncovered point is retained exactly once. */
    fun subtract(other: FrameCoverage): List<FrameCoverage> {
        val cut = intersection(other) ?: return listOf(this)
        return listOf(
                FrameCoverage(left, bottom, right, cut.bottom),
                FrameCoverage(left, cut.top, right, top),
                FrameCoverage(left, cut.bottom, cut.left, cut.top),
                FrameCoverage(cut.right, cut.bottom, right, cut.top),
            )
            .filter { it.width > 0 && it.height > 0 }
    }

    fun union(other: FrameCoverage) =
        FrameCoverage(
            minOf(left, other.left),
            minOf(bottom, other.bottom),
            maxOf(right, other.right),
            maxOf(top, other.top),
        )

    val width
        get() = right - left

    val height
        get() = top - bottom

    companion object {
        fun viewport(width: Int, height: Int, zoom: Float, x: Float, y: Float): FrameCoverage {
            val aspect = width.toFloat() / height
            val sx = zoom / maxOf(1f, aspect)
            val sy = sx * aspect
            return FrameCoverage((-1 - x) / sx, (-1 - y) / sy, (1 - x) / sx, (1 - y) / sy)
        }

        fun scene(scene: RenderScene): FrameCoverage {
            var left = Float.POSITIVE_INFINITY
            var bottom = left
            var right = Float.NEGATIVE_INFINITY
            var top = right
            fun point(x: Float, y: Float) {
                left = minOf(left, x)
                bottom = minOf(bottom, y)
                right = maxOf(right, x)
                top = maxOf(top, y)
            }
            // RenderScene.read has already converted tile bounds to world coordinates.
            fun tile(t: RenderTile) {
                point(t.minX, t.minY)
                point(t.maxX, t.maxY)
            }
            scene.levels.forEach { level -> level.forEach { tile(it) } }
            scene.fillTiles.forEach { tile(it) }
            scene.blocks.placements.forEach { tile(it.bounds) }
            scene.images.forEach { image ->
                for (offset in 0 until image.vertices.limit() step 16) point(
                    image.vertices.getFloat(offset),
                    image.vertices.getFloat(offset + 4),
                )
            }
            return FrameCoverage(left, bottom, right, top)
        }
    }
}
