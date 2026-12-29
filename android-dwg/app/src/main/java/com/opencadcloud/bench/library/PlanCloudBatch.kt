package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CLOUD_NOTE_BYTES = 2048
private const val CLOUD_RECORD_BYTES = 4 * 8 + 1 + 2 + CLOUD_NOTE_BYTES

internal fun DrawingSaveRequest.planCloudBatch(epochSeconds: Long): ByteArray? {
    if (drawing || savedText || submitted.any { it.mtext }) return null
    return encodePlanCloudBatch(epochSeconds, handle, delete, MarkupWrite(rect, note, color), batch)
}

// A batch request repeats its first write in the single-item fields.
// Only new clouds get timestamps. Edits keep the original block name and timestamp.
internal fun encodePlanCloudBatch(
    epochSeconds: Long, handle: Long, delete: Boolean, single: MarkupWrite, batch: List<MarkupWrite>,
): ByteArray? {
    if (handle < 0L || (delete && handle == 0L) || (handle != 0L && batch.isNotEmpty())) return null
    val items = batch.ifEmpty { listOf(single) }
    if (items.size !in 1..DraftSession.MAX_MARKUPS) return null
    val packet = when {
        handle == 0L -> {
            if (epochSeconds !in 1L until 253402300800L) return null
            ByteBuffer.allocate(11 + items.size * CLOUD_RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .put(0).putShort(items.size.toShort()).putLong(epochSeconds)
        }
        delete -> {
            if (!single.validCloudRect() || single.note.isNotEmpty()) return null
            return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).put(2).putLong(handle).array()
        }
        else -> ByteBuffer.allocate(9 + CLOUD_RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .put(1).putLong(handle)
    }
    for (item in items) {
        if (!item.validCloudRect() || item.note.length !in 1..CLOUD_NOTE_BYTES || item.note.isBlank() ||
            item.note.any { it.isSurrogate() || (it.isISOControl() && it != '\n' && it != '\t') }) return null
        val bytes = item.note.toByteArray(Charsets.UTF_8)
        if (bytes.size > CLOUD_NOTE_BYTES) return null
        for (coordinate in item.rect) packet.putDouble(coordinate)
        packet.put(item.color.toByte()).putShort(bytes.size.toShort()).put(bytes)
    }
    return packet.array().copyOf(packet.position())
}

private fun MarkupWrite.validCloudRect(): Boolean {
    if (erasePenHandle != 0L || color !in markupPalette || rect.size != 4) return false
    val (x, y, width, height) = rect
    return x in -1e8..1e8 && y in -1e8..1e8 && width > 0 && height > 0 &&
        x + width > x && x + width <= 1e8 && y + height > y && y + height <= 1e8
}
