package com.opencadcloud.bench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Typeface
import android.content.res.AssetManager
import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.util.LruCache
import androidx.compose.ui.graphics.toArgb
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// Color bitmap glyphs have no CAD outline. Use a vector face only on emoji clusters,
// otherwise the emoji font also changes the advances of spaces and ordinary digits.
private class EmojiFace(val face: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(paint: TextPaint) { paint.typeface = face }
    override fun updateMeasureState(paint: TextPaint) { paint.typeface = face }
}

private fun withVectorEmoji(text: String, face: () -> Typeface): CharSequence {
    if (text.none { it.isHighSurrogate() || it == '\ufe0f' || it in '\u2300'..'\u2bff' }) return text
    val clusters = BreakIterator.getCharacterInstance(java.util.Locale.ROOT).apply { setText(text) }
    val styled = SpannableString(text)
    var start = clusters.first()
    while (start < text.length) {
        val end = clusters.next()
        val code = text.codePointAt(start)
        if (UCharacter.hasBinaryProperty(code, UProperty.EMOJI_PRESENTATION) ||
            text.substring(start, end).contains('\ufe0f')) {
            styled.setSpan(EmojiFace(face()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        start = end
    }
    return styled
}

/** The live bitmap and the reloaded DWG outline share paint, baselines and paragraph bounds. */
internal fun markupParagraph(text: String, emojiFace: () -> Typeface): StaticLayout {
    val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = MARKUP_FONT
    }
    val styled = withVectorEmoji(text, emojiFace)
    val width = ceil(Layout.getDesiredWidth(styled, paint)).toInt().coerceAtLeast(1) + 2
    return StaticLayout.Builder.obtain(styled, 0, styled.length, paint, width)
        .setIncludePad(false).setLineSpacing(MARKUP_LINE - paint.fontSpacing, 1f).build()
}

/** Preserve whole shaped runs and position them using the editor's measured advances. */
internal fun StaticLayout.boxLinePath(line: Int, row: String, path: Path) {
    val baseline = getLineBaseline(line).toFloat()
    val first = getLineStart(line)
    val end = first + row.length
    val styled = text as? Spanned
    if (styled == null || styled.getSpans(first, end, EmojiFace::class.java).isEmpty()) {
        paint.getTextPath(row, 0, row.length, getLineLeft(line), baseline, path)
        return
    }
    val segment = Path()
    val runPaint = TextPaint(paint)
    var start = first
    while (start < end) {
        val stop = styled.nextSpanTransition(start, end, EmojiFace::class.java)
        val emoji = styled.getSpans(start, stop, EmojiFace::class.java).firstOrNull()
        runPaint.typeface = emoji?.face ?: paint.typeface
        val x = minOf(getPrimaryHorizontal(start), getPrimaryHorizontal(stop))
        segment.rewind()
        runPaint.getTextPath(row, start - first, stop - first, x, baseline, segment)
        path.addPath(segment)
        start = stop
    }
}

/** Model-space overlay. Camera changes never invalidate glyphs or rebuild this packet. */
internal class MarkupPacket(assets: AssetManager) {
    private val emojiFace by lazy { Typeface.createFromAsset(assets, "fonts/NotoEmoji-Variable.ttf") }
    private data class Mask(val w: Int, val h: Int, val pixels: ByteArray, val width: Int, val height: Int)
    private val cache = object : LruCache<Pair<String, Int>, Mask>(LIMIT) {
        override fun sizeOf(key: Pair<String, Int>, value: Mask) = value.pixels.size
    }

    private fun raster(lines: MarkupLines, maxBytes: Int): Mask {
        val key = lines.display to maxBytes
        cache.get(key)?.let { return it }
        val layout = markupParagraph(lines.display) { emojiFace }
        val width = layout.width
        val height = layout.height.coerceAtLeast(1)
        var scale = minOf(2.0, sqrt(maxBytes.toDouble() / (width * height.toDouble())))
        while (true) {
            val w = (width * scale).toInt().coerceAtLeast(1)
            val h = (height * scale).toInt().coerceAtLeast(1)
            if (w.toLong() * h <= maxBytes && w <= 4096 && h <= 4096) {
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
                val pixels = try {
                    val canvas = Canvas(bitmap)
                    canvas.scale(w.toFloat() / width, h.toFloat() / height)
                    layout.draw(canvas)
                    val raw = ByteArray(bitmap.byteCount)
                    bitmap.copyPixelsToBuffer(ByteBuffer.wrap(raw))
                    if (bitmap.rowBytes == w) raw else ByteArray(w * h).also { out ->
                        for (y in 0 until h)
                            raw.copyInto(out, y * w, y * bitmap.rowBytes, y * bitmap.rowBytes + w)
                    }
                } finally { bitmap.recycle() }
                return Mask(w, h, pixels, width, height).also { cache.put(key, it) }
            }
            scale *= .8
        }
    }

    fun encode(notes: List<MarkupDraft>, stroke: Float): ByteArray? {
        if (notes.isEmpty()) return null
        val header = 16 + notes.size * 48
        val share = markupMaskBudget(notes.size)
        val masks = notes.map { if (it.note.isEmpty()) null else raster(MarkupLines(it.note), share) }
        val packet = ByteBuffer.allocate(header + masks.sumOf { it?.pixels?.size ?: 0 })
            .order(ByteOrder.LITTLE_ENDIAN)
        // Native code replaces the first four words with a checked indirect command.
        packet.putInt(notes.size)
        var offset = header
        notes.forEachIndexed { index, draft ->
            val a = draft.start
            val b = draft.end
            packet.position(16 + index * 48)
            packet.putFloat(a.x.toFloat()).putFloat(a.y.toFloat())
                .putFloat(b.x.toFloat()).putFloat(b.y.toFloat())
                .putInt(markupColor(draft.color).toArgb())
            val mask = masks[index]
            if (mask != null) {
                val w = abs(a.x - b.x)
                val h = abs(a.y - b.y)
                val lines = MarkupLines(draft.note)
                val cap = lines.fit(w, h)
                val scale = cap * lines.paragraphScale(mask.width, mask.height, .8 * w / cap)
                packet.putInt(mask.w).putInt(mask.h).putInt(offset)
                    .putFloat((mask.width * scale).toFloat()).putFloat((mask.height * scale).toFloat())
                mask.pixels.copyInto(packet.array(), offset)
                offset += mask.pixels.size
            }
            // Zero width collapses the box edge triangles without affecting its text mask.
            packet.putFloat(16 + index * 48 + 40, if (draft.hideFrame) 0f else stroke)
            // The final word selects a temporary text box instead of cloud arcs.
            if (draft.mtext) packet.putInt(16 + index * 48 + 44, 1)
        }
        return packet.array()
    }

}

// The native indirect draw command occupies 16 bytes followed by 12 words per cloud.
private const val LIMIT = 2 * 1024 * 1024
internal fun markupMaskBudget(count: Int): Int {
    require(count in 1..((LIMIT - 16) / 49))
    return minOf(384 * 1024, (LIMIT - 16) / count - 48)
}
