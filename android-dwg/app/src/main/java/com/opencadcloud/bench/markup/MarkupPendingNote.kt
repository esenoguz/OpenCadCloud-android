package com.opencadcloud.bench

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import kotlin.math.*

/** Same Unicode columns and line breaks as AnnotationGeometry.Create. No changes to saved text. */
internal class MarkupLines(source: String) : OffsetMapping {
    private val breaks = mutableListOf<Int>()
    var columns = 1
        private set
    var rows = 1
        private set
    val display = buildString {
        var column = 0
        var index = 0
        while (index < source.length) {
            val point = source.codePointAt(index)
            if (point == 10 || column == 24) {
                if (point != 10) breaks.add(index)
                append('\n')
                rows++
                column = 0
            }
            if (point != 10) {
                appendCodePoint(point)
                columns = max(columns, ++column)
            }
            index += Character.charCount(point)
        }
    }

    override fun originalToTransformed(offset: Int) = offset + breaks.count { it <= offset }
    override fun transformedToOriginal(offset: Int): Int {
        var original = offset
        for (at in breaks) if (original > at) original-- else break
        return original
    }

    fun fit(w: Double, h: Double) = min(w * .8 / (columns * 1.2), h * .8 / (rows * 1.8))

    // Drawing units per layout pixel, relative to the capital height saved by cg_box_layout.
    fun paragraphScale(width: Int, height: Int, wrap: Double): Double {
        val horizontal = if (wrap > 0.0) wrap / width else Double.POSITIVE_INFINITY
        return minOf(1.0 / MARKUP_EM, horizontal, rows * 1.8 / height)
    }
}

internal fun markupTransform(text: AnnotatedString): TransformedText {
    val lines = MarkupLines(text.text)
    return TransformedText(AnnotatedString(lines.display), lines)
}

// Measure once in fixed text units. Zoom scales the entire paragraph, never its wrap width.
internal const val MARKUP_EM = 36f
internal const val MARKUP_FONT = MARKUP_EM * 1.33f
internal const val MARKUP_LINE = MARKUP_EM * 1.8f

@Composable
internal fun markupNoteStyle(color: Color) = with(LocalDensity.current) {
    // DWG specifies capital height. Android font size includes ascenders and descenders.
    TextStyle(color = color, fontSize = MARKUP_FONT.toSp(), lineHeight = MARKUP_LINE.toSp(),
        textAlign = TextAlign.Left)
}

@Composable
internal fun markupParagraphWidth(lines: MarkupLines, style: TextStyle): Int {
    val measurer = rememberTextMeasurer()
    return remember(measurer, lines, style) {
        // One fixed paragraph width also prevents a short final line drifting on zoom.
        measurer.measure(lines.display, style, softWrap = false).size.width + 2
    }
}

internal fun Modifier.markupPosition(
    lines: MarkupLines, w: Int, a: MeasurePoint, b: MeasurePoint, camera: DrawingTransform,
) =
    layout { measurable, constraints ->
        val child = measurable.measure(Constraints(minWidth = w, maxWidth = w, maxHeight = 60000))
        val width = camera.pixels(abs(a.x - b.x))
        val height = camera.pixels(abs(a.y - b.y))
        val center = camera.screen(MeasurePoint((a.x + b.x) / 2, (a.y + b.y) / 2))
        val scale = minOf(lines.fit(width, height) / MARKUP_EM, width * .8 / w,
            height * .8 / child.height.coerceAtLeast(1)).toFloat()
        layout(constraints.maxWidth, constraints.maxHeight) {
            child.placeWithLayer(0, 0) {
                transformOrigin = TransformOrigin.Center
                rotationZ = -Math.toDegrees(camera.rotation).toFloat()
                scaleX = scale
                scaleY = scale
                translationX = (center.x - child.width / 2.0).toFloat()
                translationY = (center.y - child.height / 2.0).toFloat()
            }
        }
    }
