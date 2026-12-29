package com.opencadcloud.bench

/** Conservative world-space coverage: never show a cached frame with missing regions. */
internal data class FrameCoverage(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
) {
    fun unrotate(angle: Double): FrameCoverage {
        if (angle == 0.0) return this
        val inverse = DrawingTransform(rotation = -angle)
        val corners = listOf(inverse.rotated(left.toDouble(), bottom.toDouble()),
            inverse.rotated(left.toDouble(), top.toDouble()),
            inverse.rotated(right.toDouble(), bottom.toDouble()),
            inverse.rotated(right.toDouble(), top.toDouble()))
        return FrameCoverage(Math.nextDown(corners.minOf { it.x }.toFloat()),
            Math.nextDown(corners.minOf { it.y }.toFloat()),
            Math.nextUp(corners.maxOf { it.x }.toFloat()),
            Math.nextUp(corners.maxOf { it.y }.toFloat()))
    }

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
            // Match Vulkan detail residency even when lineweights are enabled
            // after loading. A 13-pixel stroke reaches beyond its centerline.
            val gx = 1f + 14f / width
            val gy = 1f + 14f / height
            return FrameCoverage((-gx - x) / sx, (-gy - y) / sy, (gx - x) / sx, (gy - y) / sy)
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
            for (level in scene.levels) {
                level.forEachLineTile { _, _, _, minX, minY, maxX, maxY ->
                    point(minX, minY)
                    point(maxX, maxY)
                }
            }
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
