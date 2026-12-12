package com.opencadcloud.bench

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import kotlin.math.*
import kotlinx.coroutines.delay

internal data class MarkupFrame(
    val center: MeasurePoint,
    val x: Float,
    val y: Float,
    val scale: Float,
)

internal fun markupFrame(
    a: MeasurePoint,
    b: MeasurePoint,
    width: Int,
    height: Int,
    margin: Float,
    footer: Float,
): MarkupFrame {
    val usableWidth = (width - 2 * margin).coerceAtLeast(1f)
    val usableHeight = (height - footer - 2 * margin).coerceAtLeast(1f)
    // The arcs extend beyond the rectangle by about 5% on each edge.
    val scale =
        min(
                usableWidth / (abs(a.x - b.x) * 1.12).coerceAtLeast(1e-9),
                usableHeight / (abs(a.y - b.y) * 1.12).coerceAtLeast(1e-9),
            )
            .toFloat()
    return MarkupFrame(
        MeasurePoint((a.x + b.x) / 2, (a.y + b.y) / 2),
        width / 2f,
        margin + usableHeight / 2,
        scale,
    )
}

/**
 * One absolute destination, including the IME's final inset rather than every intermediate inset.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MarkupFocus(
    view: DrawingView,
    a: MeasurePoint,
    b: MeasurePoint,
    available: IntSize,
    footer: Float,
    keyboardExpected: Boolean,
) {
    val density = LocalDensity.current
    val ime = WindowInsets.ime.getBottom(density)
    val targetIme = WindowInsets.imeAnimationTarget.getBottom(density)
    val finalHeight = available.height - (targetIme - ime).coerceAtLeast(0)
    val margin = with(density) { 20.dp.toPx() }
    var allowHardwareKeyboard by remember { mutableStateOf(false) }
    var lastFrame by remember(a, b) { mutableStateOf<MarkupFrame?>(null) }
    val ready = !keyboardExpected || targetIme > 0 || ime > 0 || allowHardwareKeyboard
    DisposableEffect(view, a, b) {
        val t = view.transform
        val center = MeasurePoint((a.x + b.x) / 2, (a.y + b.y) / 2)
        val p = t.screen(center)
        view.markupCamera(center, p.x.toFloat(), p.y.toFloat(), t.zoom * min(t.width, t.height) / 2)
        onDispose { view.releaseMarkupCamera() }
    }
    LaunchedEffect(Unit) {
        delay(500)
        allowHardwareKeyboard = true
    }
    LaunchedEffect(
        a,
        b,
        ready,
        available.width,
        finalHeight,
        footer,
        margin,
    ) {
        if (available.width <= 0 || footer <= 0 || finalHeight <= footer + 2 * margin)
            return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        // Settle IME/split-window updates before fitting once to the final usable rectangle.
        delay(120)
        val target = markupFrame(a, b, available.width, finalHeight, margin, footer)
        if (target == lastFrame) return@LaunchedEffect
        val t = view.transform
        val initial = t.screen(target.center)
        val startScale = (t.zoom * min(t.width, t.height) / 2).coerceAtLeast(.0001f)
        Animatable(0f).animateTo(1f, tween(400, easing = FastOutSlowInEasing)) {
            val scale = exp(ln(startScale) + (ln(target.scale) - ln(startScale)) * value)
            view.markupCamera(
                target.center,
                initial.x.toFloat() + (target.x - initial.x.toFloat()) * value,
                initial.y.toFloat() + (target.y - initial.y.toFloat()) * value,
                scale,
            )
        }
        lastFrame = target
        view.finishGesture()
    }
}
