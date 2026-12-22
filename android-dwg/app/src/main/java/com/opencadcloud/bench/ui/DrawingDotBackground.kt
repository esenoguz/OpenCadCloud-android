package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp

@Composable
internal fun DrawingDotBackground(view: DrawingView?, color: androidx.compose.ui.graphics.Color, loaded: Boolean) {
    if (loaded && view != null) {
        val density = androidx.compose.ui.platform.LocalDensity.current.density
        DisposableEffect(view, color, density) {
            view.grid(color.toArgb(), density)
            onDispose { view.grid(0, 0f) }
        }
        return
    }
    val camera = remember(view) { mutableStateOf(view?.transform ?: DrawingTransform()) }
    DisposableEffect(view) {
        view?.onBackgroundCameraChanged = { camera.value = view.transform }
        onDispose { view?.onBackgroundCameraChanged = null }
    }
    val paint = remember(color) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toArgb()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
    }
    // Submit the grid in batches to reduce display-list overhead.
    val points = remember { FloatArray(4096) }
    Canvas(Modifier.fillMaxSize()) {
        // Drawing-phase state reads avoid recomposing the interface during navigation.
        val grid = DrawingDotGrid.from(camera.value, 19.dp.toPx())
        paint.strokeWidth = 1.2.dp.toPx()
        val canvas = drawContext.canvas.nativeCanvas
        var used = 0
        var x = grid.x
        while (x < size.width) {
            var y = grid.y
            while (y < size.height) {
                points[used++] = x
                points[used++] = y
                if (used == points.size) {
                    canvas.drawPoints(points, 0, used, paint)
                    used = 0
                }
                y += grid.step
            }
            x += grid.step
        }
        if (used > 0) canvas.drawPoints(points, 0, used, paint)
    }
}
