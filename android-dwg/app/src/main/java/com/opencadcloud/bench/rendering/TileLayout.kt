package com.opencadcloud.bench

import kotlin.math.*

/** Screen-error LOD with a bounded visible working set; source geometry remains untouched. */
internal object TileLayout {
    const val PIXELS = 512
    const val GUTTER = 2

    fun captureFreshFrame(
        moving: Boolean,
        zoomIn: Boolean,
        reused: Boolean,
        exactGesture: Boolean,
    ) = (!moving || zoomIn) && (!reused || (!moving && exactGesture))

    data class Key(val level: Int, val x: Long, val y: Long) {
        val units
            get() = PIXELS / 2.0.pow(level).toFloat()

        val bounds
            get() =
                FrameCoverage(
                    (x * units).toFloat(),
                    (y * units).toFloat(),
                    ((x + 1) * units).toFloat(),
                    ((y + 1) * units).toFloat(),
                )

        val padded
            get(): FrameCoverage {
                val b = bounds
                val pad = units * GUTTER / PIXELS
                return FrameCoverage(b.left - pad, b.bottom - pad, b.right + pad, b.top + pad)
            }
    }

    fun visible(view: FrameCoverage, pixelsPerUnit: Float, scene: FrameCoverage): List<Key> {
        if (!view.intersects(scene) || !pixelsPerUnit.isFinite() || pixelsPerUnit <= 0)
            return emptyList()
        var level = ceil(log2(pixelsPerUnit.toDouble())).toInt().coerceIn(-24, 24)
        while (
            level > -24 &&
                (ceil(view.width / (PIXELS / 2.0.pow(level))) + 1) *
                    (ceil(view.height / (PIXELS / 2.0.pow(level))) + 1) > 40
        ) level--
        return atLevel(view, scene, level)
    }

    /** Keep one bounded in-flight tile near the current scale and viewport. */
    fun keepWork(key: Key, view: FrameCoverage, density: Float): Boolean {
        val ratio = density / 2.0.pow(key.level).toFloat()
        val near =
            FrameCoverage(
                view.left - view.width * .3f,
                view.bottom - view.height * .3f,
                view.right + view.width * .3f,
                view.top + view.height * .3f,
            )
        return ratio in .25f..2.7f && key.bounds.intersects(near)
    }

    /** One density for the entire visible drawing, or no raster replacement at all. */
    fun completeLevel(
        view: FrameCoverage,
        pixelsPerUnit: Float,
        scene: FrameCoverage,
        available: Set<Key>,
    ): List<Key> {
        for (level in available.map { it.level }.distinct().sortedDescending()) {
            val ratio = pixelsPerUnit / 2.0.pow(level).toFloat()
            if (ratio !in .5f..1.35f) continue
            val keys = atLevel(view, scene, level)
            if (keys.isNotEmpty() && keys.all { it in available }) return keys
        }
        return emptyList()
    }

    fun reusable(
        image: FrameCoverage,
        imageWidth: Int,
        view: FrameCoverage,
        width: Int,
        scene: FrameCoverage,
    ): Boolean {
        val ratio = (width / view.width) / (imageWidth / image.width)
        return ratio in .75f..1.35f && (image.contains(view) || image.contains(scene))
    }

    private fun atLevel(view: FrameCoverage, scene: FrameCoverage, level: Int): List<Key> {
        if (!view.intersects(scene)) return emptyList()
        val size = PIXELS / 2.0.pow(level)
        val l = floor(maxOf(view.left, scene.left) / size).toLong()
        val r = floor(minOf(view.right, scene.right) / size).toLong()
        val b = floor(maxOf(view.bottom, scene.bottom) / size).toLong()
        val t = floor(minOf(view.top, scene.top) / size).toLong()
        if (r - l > 64 || t - b > 64 || (r - l + 1) * (t - b + 1) > 64)
            return emptyList() // invalid/extreme viewport: exact path remains
        val cx = (view.left + view.right) / 2
        val cy = (view.bottom + view.top) / 2
        return (b..t)
            .flatMap { y -> (l..r).map { x -> Key(level, x, y) } }
            .sortedBy {
                val box = it.bounds
                abs((box.left + box.right) / 2 - cx) + abs((box.bottom + box.top) / 2 - cy)
            }
    }
}
