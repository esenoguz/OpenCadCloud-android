package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

private const val MAX_NOTE_BYTES = 2048
private const val MAX_BOX_RECORD = 4 * 8 + 1 + 2 + MAX_NOTE_BYTES

internal fun DrawingSaveRequest.planBoxChange(): ByteArray? {
    if (!savedText || drawing || batch.isNotEmpty()) return null
    return encodePlanBoxChange(handle, delete, rect, color, note)
}

// A saved edit addresses one existing MTEXT handle. There is no batch count.
internal fun encodePlanBoxChange(
    handle: Long, delete: Boolean, rect: DoubleArray, color: Int, note: String,
): ByteArray? {
    if (handle <= 0L) return null
    val packet = ByteBuffer.allocate(if (delete) 9 else 9 + MAX_BOX_RECORD).order(ByteOrder.LITTLE_ENDIAN)
    packet.putLong(handle)
    if (delete) return packet.put(2).array()
    if (rect.size != 4 || rect[2] <= 0 || rect[3] <= 0) return null
    val (x, y, width, height) = rect
    packet.put(1)
    if (!packet.putBox(x, y, x + width, y + height, color, note)) return null
    return packet.array().copyOf(packet.position())
}

// The editor sends a single MTEXT. A box additionally sends a closed frame.
// Reserve the high bit of the count for an unframed single record.
internal fun planStandaloneText(payload: String, color: Int): ByteArray? {
    val separator = payload.indexOf('\n')
    if (separator !in 1..160 || payload.length - separator - 1 !in 1..MAX_NOTE_BYTES) return null
    val fields = payload.substring(0, separator).split(' ')
    if (fields.size != 8 || fields[0] != DraftTool.MTEXT.ordinal.toString() ||
        fields[1] != "0" || fields[3] != "2") return null
    val (x, y, u, v) = fields.drop(4).map { it.boxNumber() ?: return null }
    if (!boxHeight(fields[2], y, v, 4.0)) return null
    val packet = ByteBuffer.allocate(2 + MAX_BOX_RECORD).order(ByteOrder.LITTLE_ENDIAN)
    packet.putShort(0x8001.toShort())
    if (!packet.putBox(x, y, u, v, color, payload.substring(separator + 1))) return null
    return packet.array().copyOf(packet.position())
}

internal fun planBoxBatch(batch: List<MarkupWrite>): ByteArray? {
    if (batch.size !in 2..512 || batch.size % 2 != 0) return null
    val count = batch.size / 2
    val packet = ByteBuffer.allocate(2 + count * MAX_BOX_RECORD).order(ByteOrder.LITTLE_ENDIAN)
    packet.putShort(count.toShort())
    val placeholder = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
    for (i in batch.indices step 2) {
        val command = batch[i]
        val frame = batch[i + 1]
        if (frame.color != command.color ||
            command.erasePenHandle != 0L || frame.erasePenHandle != 0L ||
            !command.rect.contentEquals(placeholder) || !frame.rect.contentEquals(placeholder)) return null

        val separator = command.note.indexOf('\n')
        if (separator !in 1..160 || command.note.length - separator - 1 !in 1..MAX_NOTE_BYTES ||
            frame.note.length > 256 || !frame.note.endsWith("\nTEXT_FRAME")) return null
        val text = command.note.substring(separator + 1)

        val header = command.note.substring(0, separator).split(' ')
        val outline = frame.note.removeSuffix("\nTEXT_FRAME").split(' ')
        if (header.size != 8 || header[0] != DraftTool.MTEXT.ordinal.toString() ||
            header[1] != "0" || header[3] != "2" || outline.size != 12 ||
            outline[0] != DraftTool.POLYLINE.ordinal.toString() || outline[1] != "1" ||
            outline[3] != "4") return null
        val (x, y, u, v) = header.drop(4).map { it.boxNumber() ?: return null }
        if (outline.drop(4) != listOf(header[4], header[5], header[6], header[5],
                header[6], header[7], header[4], header[7])) return null
        if (!boxHeight(header[2], y, v, 4.0) || !boxHeight(outline[2], x, u, 25.0)) return null

        if (!packet.putBox(x, y, u, v, command.color, text)) return null
    }
    return packet.array().copyOf(packet.position())
}

private fun ByteBuffer.putBox(
    x: Double, y: Double, u: Double, v: Double, color: Int, text: String,
): Boolean {
    if (color !in markupPalette || x == u || y == v ||
        x !in -1e8..1e8 || y !in -1e8..1e8 || u !in -1e8..1e8 || v !in -1e8..1e8) return false
    if (text.length !in 1..MAX_NOTE_BYTES || text.isBlank() ||
        text.any { it.isSurrogate() || (it.isISOControl() && it != '\n' && it != '\t') }) return false
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_NOTE_BYTES) return false
    putDouble(x).putDouble(y).putDouble(u).putDouble(v)
    put(color.toByte()).putShort(bytes.size.toShort()).put(bytes)
    return true
}

private fun String.boxNumber(): Double? =
    toDoubleOrNull()?.takeIf { it.isFinite() && it.toString() == this }

private fun boxHeight(field: String, a: Double, b: Double, divisor: Double): Boolean {
    val height = field.boxNumber() ?: return false
    val span = abs(b - a)
    if (height <= 0 || !span.isFinite() || span == 0.0 || !(a + b).isFinite()) return false
    // DraftCommand scales heights before translating coordinates to the drawing origin.
    val tolerance = 4 * (Math.ulp(a) + Math.ulp(b) + Math.ulp(span))
    return abs(height * divisor - span) <= tolerance
}
