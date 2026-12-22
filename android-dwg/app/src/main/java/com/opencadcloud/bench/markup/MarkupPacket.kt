package com.opencadcloud.bench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import androidx.compose.ui.graphics.toArgb
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Model-space overlay. Camera changes never invalidate glyphs or rebuild this packet. */
internal class MarkupPacket {
    private data class Mask(val w: Int, val h: Int, val pixels: ByteArray, val em: Float)
    private val cache = object : LruCache<Pair<String, Int>, Mask>(LIMIT) {
        override fun sizeOf(key: Pair<String, Int>, value: Mask) = value.pixels.size
    }

    private fun raster(lines: MarkupLines, maxBytes: Int): Mask {
        val key = lines.display to maxBytes
        cache.get(key)?.let { return it }
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = MARKUP_FONT
        }
        val text = lines.display
        val width = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceAtLeast(1) + 2
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setIncludePad(false).setLineSpacing(MARKUP_LINE - paint.fontSpacing, 1f).build()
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
                return Mask(w, h, pixels, (MARKUP_EM * scale).toFloat()).also { cache.put(key, it) }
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
                val scale = minOf(MarkupLines(draft.note).fit(w, h) / mask.em,
                    .8 * w / mask.w, .8 * h / mask.h)
                packet.putInt(mask.w).putInt(mask.h).putInt(offset)
                    .putFloat((mask.w * scale).toFloat()).putFloat((mask.h * scale).toFloat())
                mask.pixels.copyInto(packet.array(), offset)
                offset += mask.pixels.size
            }
            packet.putFloat(16 + index * 48 + 40, stroke)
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
