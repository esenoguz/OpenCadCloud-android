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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

// The centre is the resolved model point, not the finger position.
internal fun DrawScope.snapCross(at: Offset) {
    val arm = 3.5.dp.toPx()
    for (delta in listOf(Offset(arm, 0f), Offset(0f, arm))) {
        drawLine(Color.Black, at - delta, at + delta, 3.dp.toPx())
    }
    drawLine(Color.White, at - Offset(arm, 0f), at + Offset(arm, 0f), 1.5.dp.toPx())
    drawLine(Color.White, at - Offset(0f, arm), at + Offset(0f, arm), 1.5.dp.toPx())
}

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
        val margin = with(density) { 8.dp.toPx() }
        val clearance = with(density) { 32.dp.toPx() }
        var diameter = lensSize
        fun position() = placeLens(viewport.width.toFloat(), viewport.height.toFloat(),
            diameter, source, margin, clearance, avoid)
        var placement = position()
        // In narrow layouts a full-size side lens can overlap the finger or the table.
        while (placement == null && diameter > with(density) { 64.dp.toPx() }) {
            diameter *= .85f
            placement = position()
        }
        val atScreen = placement
        val frame = frame
        if (frame != null && atScreen != null)
            Box(
                Modifier.offset { IntOffset(atScreen.x.toInt(), atScreen.y.toInt()) }
                    .size(with(density) { diameter.toDp() })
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
                    if (snapped) {
                        drawCircle(c, 6.dp.toPx(), at, style = Stroke(1.5.dp.toPx()))
                        snapCross(at)
                    } else {
                        drawLine(c, at - Offset(9f, 0f), at + Offset(9f, 0f), 1.5f)
                        drawLine(c, at - Offset(0f, 9f), at + Offset(0f, 9f), 1.5f)
                    }
                }
            }
    }
}
