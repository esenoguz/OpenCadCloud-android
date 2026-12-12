package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp

@Composable
internal fun DrawingDotBackground(view: DrawingView?, color: androidx.compose.ui.graphics.Color) {
    val camera = remember(view) { mutableStateOf(view?.transform ?: DrawingTransform()) }
    DisposableEffect(view) {
        view?.onBackgroundCameraChanged = { camera.value = view.transform }
        onDispose { view?.onBackgroundCameraChanged = null }
    }
    Canvas(Modifier.fillMaxSize()) {
        // Drawing-phase state reads avoid recomposing the interface during navigation.
        val grid = DrawingDotGrid.from(camera.value, 19.dp.toPx())
        val radius = .6.dp.toPx()
        var x = grid.x
        while (x < size.width) {
            var y = grid.y
            while (y < size.height) {
                drawCircle(color, radius, Offset(x, y))
                y += grid.step
            }
            x += grid.step
        }
    }
}
