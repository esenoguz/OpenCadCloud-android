package com.opencadcloud.bench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

// The DWG projection has uniform scale and a downward screen Y axis.
internal fun photoDirectionAngle(origin: Offset, target: Offset, deadZone: Float): Double? {
    val delta = target - origin
    if (!delta.x.isFinite() || !delta.y.isFinite() || delta.getDistanceSquared() <= deadZone * deadZone)
        return null
    return (Math.toDegrees(atan2(-delta.y.toDouble(), delta.x.toDouble())) + 360.0) % 360.0
}

internal fun photoDirectionVector(angle: Double, length: Float): Offset {
    val radians = Math.toRadians(angle)
    return Offset(cos(radians).toFloat(), -sin(radians).toFloat()) * length
}

internal fun DrawScope.drawPhotoCone(origin: Offset, angle: Double, length: Float, editing: Boolean) {
    val ink = Color(0xff007d80)
    val stroke = if (editing) 1.dp.toPx() else .5.dp.toPx()
    val left = origin + photoDirectionVector(angle + 30, length)
    val right = origin + photoDirectionVector(angle - 30, length)
    fun arms(color: Color, width: Float) {
        drawLine(color, origin, left, width)
        drawLine(color, origin, right, width)
    }
    arms(Color.White.copy(alpha = if (editing) .9f else .55f), stroke * 2)
    arms(ink.copy(alpha = if (editing) 1f else .8f), stroke)
    if (editing) {
        drawCircle(Color.White, 6.dp.toPx(), origin)
        drawCircle(ink, 4.dp.toPx(), origin)
    }
}

@Composable
internal fun BoxScope.PhotoDirection(
    view: DrawingView,
    binding: DraftBinding,
    point: MeasurePoint,
    onCancel: () -> Unit,
    onConfirm: (Double) -> Unit,
) {
    BackHandler(onBack = onCancel)
    val model = remember(binding.frame, point) {
        binding.frame.drawingFrame()?.let { photoModelPoint(it, point.x, point.y) }
    }
    val layout = LocalAppLayout.current
    val density = LocalDensity.current
    val origin by remember(view, model) {
        derivedStateOf {
            model?.let {
                val p = view.transform.screen(it)
                Offset(p.x.toFloat(), p.y.toFloat())
            }
        }
    }
    var angle by remember(view, binding, point) {
        mutableDoubleStateOf(if ((origin?.y ?: 0f) < with(density) { 120.dp.toPx() }) 270.0 else 90.0)
    }
    Canvas(
        Modifier.fillMaxSize().pointerInput(view, binding, point) {
            val deadZone = 8.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                var change = down
                while (change.pressed) {
                    val anchor = origin ?: break
                    photoDirectionAngle(anchor, change.position, deadZone)?.let { angle = it }
                    change.consume()
                    change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                }
            }
        }
    ) {
        origin?.let { drawPhotoCone(it, angle, minOf(56.dp.toPx(), size.minDimension * .16f), true) }
    }
    Glass(
        Modifier.align(Alignment.BottomCenter).widthIn(max = layout.dockWidth)
            .padding(horizontal = layout.edge, vertical = layout.dockBottom).fillMaxWidth()
    ) {
        AdaptiveDockRow(2) {
            DockButton("close", ui("Vazgeç"), action = onCancel)
            DockButton("photo", ui("Fotoğraf ekle"), selected = true, enabled = model != null) {
                onConfirm(angle)
            }
        }
    }
}
