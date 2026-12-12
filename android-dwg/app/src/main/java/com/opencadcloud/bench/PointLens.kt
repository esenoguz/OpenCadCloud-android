package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** Shared metal-rim lens for measurement and drafting. */
@Composable
internal fun PointLens(
    source: Offset?,
    frame: DetailLens.Frame?,
    viewport: IntSize,
    lensSize: Float,
    snapped: Boolean,
    avoid: androidx.compose.ui.geometry.Rect? = null,
) {
    val density = LocalDensity.current
    source?.let { source ->
        val placement =
            placeLens(
                viewport.width.toFloat(),
                viewport.height.toFloat(),
                lensSize,
                source,
                with(density) { 8.dp.toPx() },
                with(density) { 32.dp.toPx() },
                avoid,
            )
        val frame = frame
        if (frame != null && placement != null)
            Box(
                Modifier.offset { IntOffset(placement.x.toInt(), placement.y.toInt()) }
                    .size(with(density) { lensSize.toDp() })
                    .clip(CircleShape)
            ) {
                Image(
                    frame.bitmap.asImageBitmap(),
                    ui("Yakınlaştırılmış nokta"),
                    Modifier.fillMaxSize(),
                )
                Canvas(Modifier.fillMaxSize()) {
                    val rim = 5.dp.toPx()
                    val radius = size.minDimension / 2
                    drawCircle(
                        Brush.linearGradient(
                            listOf(
                                Color(0xff52606d),
                                Color(0xfff5f8fc),
                                Color(0xff929eaa),
                                Color(0xffe5edf5),
                                Color(0xff4b5763),
                            )
                        ),
                        radius - rim / 2,
                        style = Stroke(rim),
                    )
                    drawCircle(Color(0xff303b45), radius - rim, style = Stroke(1.dp.toPx()))
                    drawCircle(
                        Brush.radialGradient(
                            listOf(Color.White.copy(alpha = .20f), Color.Transparent),
                            center = Offset(size.width * .4f, 0f),
                            radius = radius * .9f,
                        ),
                        radius - rim,
                    )
                    val at = frame.target * (size.width / frame.bitmap.width)
                    val c = if (snapped) Color(0xffffb347) else Color.White
                    drawLine(c, at - Offset(9f, 0f), at + Offset(9f, 0f), 1.5f)
                    drawLine(c, at - Offset(0f, 9f), at + Offset(0f, 9f), 1.5f)
                    if (snapped) drawCircle(c, 6.dp.toPx(), at, style = Stroke(1.5.dp.toPx()))
                }
            }
    }
}
