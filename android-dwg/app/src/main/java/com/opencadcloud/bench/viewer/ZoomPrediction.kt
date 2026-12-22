package com.opencadcloud.bench

import kotlin.math.*

/** Bounded motion forecast. Idle redraws do not erase the last input direction. */
internal class ZoomPrediction {
    private var previous: FrameCoverage? = null
    private var previousTime = 0L
    private var dx = 0f
    private var dy = 0f
    private var inward = true

    fun reset() {
        previous = null
        previousTime = 0
        dx = 0f
        dy = 0f
        inward = true
    }

    fun update(view: FrameCoverage, now: Long) {
        val old = previous
        if (old == view) return
        if (old != null) {
            val duration = ((now - previousTime) / 1e9f).coerceIn(.016f, .15f)
            dx =
                ((view.left + view.right - old.left - old.right) / 2 / duration * .10f).coerceIn(
                    -view.width * .3f,
                    view.width * .3f,
                )
            dy =
                ((view.bottom + view.top - old.bottom - old.top) / 2 / duration * .10f).coerceIn(
                    -view.height * .3f,
                    view.height * .3f,
                )
            if (abs(view.width - old.width) > old.width * .001f) inward = view.width < old.width
        }
        previous = view
        previousTime = now
    }

    fun targets(
        view: FrameCoverage,
        density: Float,
        scene: FrameCoverage,
        focusX: Float = .5f,
        focusY: Float = .5f,
    ): List<TileLayout.Key> {
        val ax = view.left + focusX.coerceIn(0f, 1f) * view.width
        val ay = view.top - focusY.coerceIn(0f, 1f) * view.height
        val cx = (view.left + view.right) / 2
        val cy = (view.bottom + view.top) / 2
        val factors = if (inward) listOf(.5f, 2f) else listOf(2f, .5f)
        val leading =
            FrameCoverage(view.left + dx, view.bottom + dy, view.right + dx, view.top + dy)
        return (TileLayout.visible(leading, density, scene) +
                factors.flatMap { f ->
                    val x = ax + (cx - ax) * f + dx
                    val y = ay + (cy - ay) * f + dy
                    TileLayout.visible(
                        FrameCoverage(
                            x - view.width * f / 2,
                            y - view.height * f / 2,
                            x + view.width * f / 2,
                            y + view.height * f / 2,
                        ),
                        density / f,
                        scene,
                    )
                })
            .distinct()
            .take(64)
    }
}
