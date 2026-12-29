package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** Familiar CAD object-snap symbols; labels provide the accessible names. */
@Composable
internal fun SnapSymbol(mode: SnapMode) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(24.dp)) {
        val stroke = 1.6.dp.toPx()
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(color, point(x, y), point(x2, y2), stroke)
        fun polygon(vararg vertices: Pair<Float, Float>) {
            val path = Path()
            vertices.forEachIndexed { i, v ->
                val p = point(v.first, v.second)
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            path.close()
            drawPath(path, color, style = Stroke(stroke))
        }
        when (mode) {
            SnapMode.ENDPOINT ->
                drawRect(
                    color,
                    point(.22f, .22f),
                    Size(size.width * .56f, size.height * .56f),
                    style = Stroke(stroke),
                )
            SnapMode.MIDPOINT -> polygon(.5f to .18f, .84f to .8f, .16f to .8f)
            SnapMode.CENTER -> drawCircle(color, size.width * .31f, style = Stroke(stroke))
            SnapMode.QUADRANT -> polygon(.5f to .1f, .9f to .5f, .5f to .9f, .1f to .5f)
            SnapMode.TANGENT -> {
                line(.12f, .2f, .88f, .2f)
                drawCircle(color, size.width * .3f, style = Stroke(stroke))
            }
            SnapMode.GEOMETRIC_CENTER -> {
                polygon(.5f to .12f, .86f to .38f, .72f to .81f, .28f to .81f, .14f to .38f)
                drawCircle(color, stroke, center)
            }
            SnapMode.NODE -> {
                drawCircle(color, size.width * .3f, style = Stroke(stroke))
                line(.18f, .18f, .82f, .82f)
                line(.18f, .82f, .82f, .18f)
            }
            SnapMode.INTERSECTION -> {
                line(.2f, .2f, .8f, .8f)
                line(.2f, .8f, .8f, .2f)
            }
            SnapMode.PERPENDICULAR -> {
                line(.22f, .15f, .22f, .8f)
                line(.22f, .8f, .85f, .8f)
                line(.22f, .57f, .45f, .57f)
                line(.45f, .57f, .45f, .8f)
            }
            SnapMode.NEAREST -> {
                polygon(.18f to .2f, .82f to .2f, .18f to .8f, .82f to .8f)
            }
            SnapMode.APPARENT_INTERSECTION -> {
                drawRect(
                    color,
                    point(.18f, .18f),
                    Size(size.width * .64f, size.height * .64f),
                    style = Stroke(stroke),
                )
                line(.25f, .25f, .75f, .75f)
                line(.25f, .75f, .75f, .25f)
            }
            SnapMode.PARALLEL -> {
                line(.16f, .7f, .64f, .22f)
                line(.36f, .82f, .84f, .34f)
            }
        }
    }
}
