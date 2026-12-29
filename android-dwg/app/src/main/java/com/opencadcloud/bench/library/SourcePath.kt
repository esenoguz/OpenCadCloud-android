package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun DrawingSaveRequest.sourcePath(allowInherited: Boolean = false): ByteArray? {
    if (!drawing || savedText || batch.isNotEmpty() || submitted.isNotEmpty()) return null
    return encodeSourcePath(note, color, handle, delete, allowInherited)
}

// Only a single plain path command may use this route. PEN, ERASE_PEN and
// TEXT_FRAME have a separate style line and keep their own writer.
internal fun encodeSourcePath(note: String, color: Int, handle: Long, delete: Boolean, allowInherited: Boolean = false): ByteArray? {
    val inherited = allowInherited && handle > 0 && color == BY_LAYER
    if (handle < 0 || (delete && handle == 0L) || (!inherited && color !in markupPalette) || note.length > 16384 ||
        !note.startsWith("1 ") || !note.endsWith('\n')) return null
    val fields = note.dropLast(1).split(' ')
    if (fields.size < 8 || fields[1] !in listOf("0", "1") ||
        fields.any { value -> value.any { it !in '0'..'9' && it !in "-+.Ee" } }) return null
    val closed = fields[1] == "1"
    val count = fields[3].toIntOrNull() ?: return null
    if (count !in 2..DraftTool.POLYLINE.limit || (closed && count < 3) || fields.size != 4 + 2 * count) return null
    val height = fields[2].toDoubleOrNull() ?: return null
    if (!height.isFinite() || height <= 0.0) return null
    val packet = ByteBuffer.allocate(11 + count * 16).order(ByteOrder.LITTLE_ENDIAN)
    val operation: Byte = when {
        delete -> 2
        handle != 0L -> 1
        else -> 0
    }
    packet.put(operation).putLong(handle).put(if (inherited) 0.toByte() else color.toByte()).put(if (closed) 1 else 0)
    for (i in 4 until fields.size) {
        val coordinate = fields[i].toDoubleOrNull()?.takeIf { it in -1e8..1e8 } ?: return null
        packet.putDouble(coordinate)
    }
    return packet.array()
}
