package com.opencadcloud.bench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke

// Small vector glyphs keep the same visual weight as the approved browser mockup.
@Composable
internal fun Glyph(kind: String, color: Color = LocalContentColor.current) {
    val Base = MaterialTheme.colorScheme.background
    Canvas(Modifier.size(LocalAppLayout.current.icon)) {
        val s = size.width / 24f
        fun line(x: Float, y: Float, a: Float, b: Float) {
            drawLine(color, Offset(x * s, y * s), Offset(a * s, b * s), 1.6f * s, StrokeCap.Round)
        }
        fun path(vararg points: Float, close: Boolean = false) {
            val p = Path()
            p.moveTo(points[0] * s, points[1] * s)
            for (i in 2 until points.size step 2) p.lineTo(points[i] * s, points[i + 1] * s)
            if (close) p.close()
            drawPath(
                p,
                color,
                style = Stroke(1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        when (kind) {
            "support" -> {
                drawCircle(color, 9.5f * s, style = Stroke(1.6f * s))
                path(9f, 9f, 10f, 7f, 13f, 7f, 15f, 9f, 15f, 11f, 12f, 13f, 12f, 14f)
                drawCircle(color, s, Offset(12f * s, 17f * s))
            }
            "layers" -> {
                path(2f, 7f, 12f, 2f, 22f, 7f, 12f, 12f, close = true)
                path(2f, 12f, 12f, 17f, 22f, 12f)
                path(2f, 17f, 12f, 22f, 22f, 17f)
            }
            "crop" -> {
                path(6f, 2f, 6f, 18f, 22f, 18f)
                path(2f, 6f, 18f, 6f, 18f, 22f)
            }
            "rotate" -> {
                drawArc(
                    color,
                    -90f,
                    285f,
                    false,
                    Offset(4f * s, 4f * s),
                    androidx.compose.ui.geometry.Size(16f * s, 16f * s),
                    style = Stroke(1.6f * s, cap = StrokeCap.Round),
                )
                path(9f, 1f, 12f, 4f, 9f, 7f)
            }
            "line" -> {
                line(4f, 20f, 20f, 4f)
                drawCircle(color, 2f * s, Offset(4f * s, 20f * s))
                drawCircle(color, 2f * s, Offset(20f * s, 4f * s))
            }
            "polyline" -> {
                path(3f, 18f, 9f, 5f, 15f, 17f, 21f, 7f)
                for ((x, y) in listOf(3f to 18f, 9f to 5f, 15f to 17f, 21f to 7f)) drawCircle(
                    color,
                    2f * s,
                    Offset(x * s, y * s),
                )
            }
            "linearDimension" -> {
                line(4f, 3f, 4f, 21f)
                line(20f, 3f, 20f, 21f)
                line(4f, 9f, 20f, 9f)
                path(7f, 6f, 4f, 9f, 7f, 12f)
                path(17f, 6f, 20f, 9f, 17f, 12f)
            }
            "alignedDimension" -> {
                line(3f, 14f, 10f, 21f)
                line(14f, 3f, 21f, 10f)
                line(6f, 17f, 17f, 6f)
                path(6f, 13f, 6f, 17f, 10f, 17f)
                path(13f, 6f, 17f, 6f, 17f, 10f)
            }
            "mtext" -> {
                path(4f, 7f, 4f, 4f, 20f, 4f, 20f, 7f)
                line(12f, 4f, 12f, 17f)
                line(8f, 17f, 16f, 17f)
                line(4f, 21f, 20f, 21f)
            }
            "history" -> {
                drawCircle(color, 8f * s, Offset(12f * s, 12f * s), style = Stroke(1.6f * s))
                path(12f, 7f, 12f, 12f, 16f, 14f)
            }
            "eraser" -> {
                path(3f, 14f, 14f, 3f, 21f, 10f, 11f, 20f, 9f, 20f, close = true)
                line(8f, 9f, 15f, 16f)
                line(11f, 20f, 21f, 20f)
            }
            "undo" -> {
                path(8f, 4f, 3f, 9f, 8f, 14f)
                val curve =
                    Path().apply {
                        moveTo(3f * s, 9f * s)
                        cubicTo(22f * s, 3f * s, 25f * s, 21f * s, 11f * s, 20f * s)
                    }
                drawPath(curve, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
            }

            "edit" -> {
                path(4f, 16f, 16f, 4f, 20f, 8f, 8f, 20f, 4f, 20f, close = true)
                line(13f, 7f, 17f, 11f)
            }
            "trash" -> {
                line(4f, 6f, 20f, 6f)
                path(8f, 6f, 8f, 3f, 16f, 3f, 16f, 6f)
                path(6f, 6f, 7f, 21f, 17f, 21f, 18f, 6f)
                line(10f, 10f, 10f, 17f)
                line(14f, 10f, 14f, 17f)
            }
            "home" -> {
                path(2f, 11f, 12f, 2f, 22f, 11f)
                path(5f, 9f, 5f, 22f, 19f, 22f, 19f, 9f)
                line(12f, 12f, 12f, 19f)
                line(8.5f, 15.5f, 15.5f, 15.5f)
            }
            "palette" -> {
                drawCircle(color, 9 * s, Offset(12 * s, 12 * s), style = Stroke(1.6f * s))
                for (p in
                    listOf(
                        Offset(7 * s, 10 * s),
                        Offset(11 * s, 6 * s),
                        Offset(17 * s, 9 * s),
                        Offset(17 * s, 15 * s),
                    )) drawCircle(color, 1.5f * s, p)
            }
            "flag" -> {
                line(5f, 3f, 5f, 22f)
                path(5f, 4f, 12f, 3f, 17f, 6f, 22f, 5f, 22f, 15f, 17f, 16f, 12f, 13f, 5f, 14f)
            }
            "photo" -> {
                path(20f, 13f, 20f, 21f, 3f, 21f, 3f, 4f, 12f, 4f)
                drawCircle(color, 1.7f * s, Offset(8 * s, 9 * s), style = Stroke(1.6f * s))
                path(3f, 18f, 8f, 13f, 12f, 17f, 15f, 14f, 20f, 19f)
                line(18f, 2f, 18f, 10f)
                line(14f, 6f, 22f, 6f)
            }
            "attach" -> {
                val p = Path()
                p.moveTo(21 * s, 11 * s)
                p.lineTo(12 * s, 20 * s)
                p.cubicTo(6 * s, 26 * s, -2 * s, 18 * s, 4 * s, 12 * s)
                p.lineTo(13 * s, 3 * s)
                p.cubicTo(18 * s, -2 * s, 24 * s, 4 * s, 19 * s, 9 * s)
                p.lineTo(10 * s, 18 * s)
                p.cubicTo(7 * s, 21 * s, 3 * s, 17 * s, 6 * s, 14 * s)
                p.lineTo(15 * s, 5 * s)
                drawPath(p, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
            }
            "link" -> {
                val p = Path()
                p.moveTo(10 * s, 7 * s)
                p.lineTo(13 * s, 4 * s)
                p.cubicTo(19 * s, -2 * s, 26 * s, 5 * s, 20 * s, 11 * s)
                p.lineTo(17 * s, 14 * s)
                p.moveTo(7 * s, 10 * s)
                p.lineTo(4 * s, 13 * s)
                p.cubicTo(-2 * s, 19 * s, 5 * s, 26 * s, 11 * s, 20 * s)
                p.lineTo(14 * s, 17 * s)
                drawPath(p, color, style = Stroke(1.6f * s, cap = StrokeCap.Round))
                line(8f, 16f, 16f, 8f)
            }
            "share" -> {
                path(8f, 12f, 17f, 6f)
                path(8f, 12f, 17f, 18f)
                drawCircle(color, 3 * s, Offset(6 * s, 12 * s), style = Stroke(1.6f * s))
                drawCircle(color, 3 * s, Offset(19 * s, 5 * s), style = Stroke(1.6f * s))
                drawCircle(color, 3 * s, Offset(19 * s, 19 * s), style = Stroke(1.6f * s))
            }
            "logout" -> {
                path(10f, 3f, 4f, 3f, 4f, 21f, 10f, 21f)
                line(9f, 12f, 22f, 12f)
                path(17f, 7f, 22f, 12f, 17f, 17f)
            }
            "save" -> {
                path(3f, 3f, 17f, 3f, 21f, 7f, 21f, 21f, 3f, 21f, close = true)
                path(7f, 3f, 7f, 9f, 16f, 9f, 16f, 3f)
                path(7f, 21f, 7f, 14f, 17f, 14f, 17f, 21f)
            }
            "up" -> {
                path(5f, 12f, 12f, 5f, 19f, 12f)
                line(12f, 5f, 12f, 21f)
            }
            "down" -> path(6f, 9f, 12f, 15f, 18f, 9f)
            "refresh" -> {
                drawArc(
                    color,
                    35f,
                    290f,
                    false,
                    topLeft = Offset(4 * s, 4 * s),
                    size = androidx.compose.ui.geometry.Size(16 * s, 16 * s),
                    style = Stroke(1.6f * s),
                )
                path(21f, 3f, 21f, 9f, 15f, 9f)
            }
            "menu" -> {
                line(4f, 5f, 20f, 5f)
                line(4f, 12f, 20f, 12f)
                line(4f, 19f, 20f, 19f)
            }
            "back" -> {
                path(14f, 5f, 7f, 12f, 14f, 19f)
                line(7f, 12f, 21f, 12f)
            }
            "measure" -> {
                path(3f, 7f, 7f, 3f, 21f, 17f, 17f, 21f, 3f, 7f)
                for (i in 0..3) line(8f + i * 3, 6f + i * 3, 6f + i * 3, 8f + i * 3)
            }
            "area" -> {
                val p = Path()
                p.moveTo(5 * s, 19 * s)
                p.lineTo(10 * s, 4 * s)
                p.lineTo(21 * s, 17 * s)
                p.close()
                drawPath(p, color.copy(alpha = .12f))
                drawPath(
                    p,
                    color,
                    style =
                        Stroke(
                            1.5f * s,
                            cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.5f * s, 2.5f * s)),
                        ),
                )
                listOf(Offset(5 * s, 19 * s), Offset(10 * s, 4 * s), Offset(21 * s, 17 * s))
                    .forEach { drawCircle(color, 1.8f * s, it) }
            }
            "files" -> {
                val p = Path()
                p.moveTo(6 * s, 14 * s)
                p.lineTo(7.5f * s, 11.1f * s)
                p.quadraticBezierTo(8 * s, 10 * s, 9.2f * s, 10 * s)
                p.lineTo(20 * s, 10 * s)
                p.quadraticBezierTo(22.6f * s, 10 * s, 21.9f * s, 12.6f * s)
                p.lineTo(20.4f * s, 18.6f * s)
                p.quadraticBezierTo(20 * s, 20 * s, 18.5f * s, 20 * s)
                p.lineTo(4 * s, 20 * s)
                p.quadraticBezierTo(2 * s, 20 * s, 2 * s, 18 * s)
                p.lineTo(2 * s, 5 * s)
                p.quadraticBezierTo(2 * s, 3 * s, 4 * s, 3 * s)
                p.lineTo(7.9f * s, 3 * s)
                p.quadraticBezierTo(9 * s, 3 * s, 9.6f * s, 3.9f * s)
                p.lineTo(10.4f * s, 5.1f * s)
                p.quadraticBezierTo(11 * s, 6 * s, 12.1f * s, 6 * s)
                p.lineTo(18 * s, 6 * s)
                p.quadraticBezierTo(20 * s, 6 * s, 20 * s, 8 * s)
                p.lineTo(20 * s, 10 * s)
                drawPath(
                    p,
                    color,
                    style = Stroke(1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            "cloud" -> {
                val p = Path()
                p.moveTo(6 * s, 19 * s)
                p.cubicTo(0f, 19 * s, 0f, 10 * s, 6 * s, 10 * s)
                p.cubicTo(6 * s, 1 * s, 19 * s, 1 * s, 19 * s, 10 * s)
                p.cubicTo(25 * s, 10 * s, 25 * s, 19 * s, 19 * s, 19 * s)
                p.close()
                drawPath(
                    p,
                    color,
                    style = Stroke(1.7f * s, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            "mark" -> {
                path(3f, 17f, 17f, 3f, 21f, 7f, 7f, 21f, 3f, 21f, close = true)
                line(5f, 3f, 21f, 19f)
                line(3f, 5f, 19f, 21f)
            }
            "download" -> {
                path(3f, 15f, 3f, 21f, 21f, 21f, 21f, 15f)
                line(12f, 2f, 12f, 16f)
                path(6f, 10f, 12f, 16f, 18f, 10f)
            }
            "check" -> path(4f, 12f, 9f, 17f, 20f, 6f)
            "close" -> {
                line(5f, 5f, 19f, 19f)
                line(19f, 5f, 5f, 19f)
            }
            "pin" -> {
                drawCircle(color, 8 * s, Offset(12 * s, 10 * s), style = Stroke(1.6f * s))
                drawCircle(color, 2.5f * s, Offset(12 * s, 10 * s), style = Stroke(1.6f * s))
                path(6f, 16f, 12f, 23f, 18f, 16f)
            }
            "issues" -> {
                for (i in 0..2) {
                    val y = 5f + i * 7f
                    drawCircle(color, 1.6f * s, Offset(3.5f * s, y * s))
                    line(9f, y, 22f, y)
                }
            }
            "tasks" -> {
                for (i in 0..2) {
                    path(2f, 5f + i * 7, 4f, 7f + i * 7, 7f, 3f + i * 7)
                    line(11f, 5f + i * 7, 22f, 5f + i * 7)
                }
            }
            "building" -> {
                path(3f, 22f, 3f, 9f, 8f, 9f, 8f, 3f, 18f, 3f, 18f, 8f, 22f, 8f, 22f, 22f, 3f, 22f)
                line(8f, 9f, 8f, 22f)
                line(18f, 8f, 18f, 22f)
                for (y in listOf(7f, 11f, 15f)) line(11f, y, 14f, y)
                path(11f, 22f, 11f, 18f, 14f, 18f, 14f, 22f)
            }
            "settings" -> {
                for (i in 0..2) {
                    line(2f, 5f + i * 7, 22f, 5f + i * 7)
                    drawCircle(
                        Base,
                        2.5f * s,
                        Offset((if (i == 1) 16f else 7f) * s, (5f + i * 7) * s),
                    )
                    drawCircle(
                        color,
                        2.5f * s,
                        Offset((if (i == 1) 16f else 7f) * s, (5f + i * 7) * s),
                        style = Stroke(1.5f * s),
                    )
                }
            }
            "next" -> path(9f, 5f, 16f, 12f, 9f, 19f)
            else -> path(4f, 2f, 15f, 2f, 21f, 8f, 21f, 22f, 4f, 22f, close = true)
        }
    }
}
