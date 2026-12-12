package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import kotlin.math.*

/** Non-interactive preview remains visible while verified DWG bytes are written. */
@Composable
internal fun MarkupPendingNote(draft: MarkupDraft, camera: DrawingTransform) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val a = camera.screen(draft.start)
    val b = camera.screen(draft.end)
    val width = abs(a.x - b.x).toFloat()
    val height = abs(a.y - b.y).toFloat()
    val inset = min(width, height) * .08f
    val w = (width - 2 * inset).toInt().coerceAtLeast(1)
    val h = (height - 2 * inset).toInt().coerceAtLeast(1)
    val font =
        remember(draft.note, w, h, density) {
            var low = .1f
            var high = with(density) { 24.sp.toPx() }
            repeat(12) {
                val mid = (low + high) / 2
                val result =
                    measurer.measure(
                        draft.note,
                        TextStyle(fontSize = with(density) { mid.toSp() }),
                        constraints = Constraints(maxWidth = w),
                    )
                if (result.size.height <= h && !result.hasVisualOverflow) low = mid else high = mid
            }
            with(density) { low.toSp() }
        }
    Box(
        Modifier.offset {
                IntOffset(
                    (min(a.x, b.x) + inset).roundToInt(),
                    (min(a.y, b.y) + inset).roundToInt(),
                )
            }
            .size(with(density) { w.toDp() }, with(density) { h.toDp() }),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            draft.note,
            color = markupColor(draft.color),
            fontSize = font,
            textAlign = TextAlign.Center,
        )
    }
}
