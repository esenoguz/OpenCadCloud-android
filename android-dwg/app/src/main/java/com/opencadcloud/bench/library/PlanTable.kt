package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun DrawingSaveRequest.planTable(): ByteArray? {
    if (!drawing || savedText || batch.isNotEmpty() || submitted.isNotEmpty()) return null
    return encodePlanTable(note, color, handle, delete)
}

internal fun encodePlanTable(payload: String, color: Int, handle: Long, delete: Boolean): ByteArray? {
    if (handle < 0L || (delete && handle == 0L) || color != 7 ||
        !payload.startsWith("7 ") || payload.length > 32768) return null

    // The UI also sends the full current table on delete. Validate the command
    // before dropping its body so another draft can never delete an INSERT.
    val separator = payload.indexOf('\n')
    if (separator < 0 || separator != payload.lastIndexOf('\n')) return null
    val fields = payload.substring(0, separator).split(' ', limit = 517)
    if (fields.size < 8 || (fields[1] != "0" && fields[1] != "1")) return null
    val hasZ = fields[1] == "1"
    val height = fields[2].tableNumber() ?: return null
    val count = fields[3].toIntOrNull() ?: return null
    if (height <= 0 || count !in 2..256 || fields[3] != count.toString() ||
        fields.size != 4 + 2 * count) return null
    val x = fields[4].tableNumber() ?: return null
    val y = fields[5].tableNumber() ?: return null
    val width = height * (if (hasZ) 66 else 46)
    val depth = count * 2.5 * height
    if (width > 1e8 || depth > 1e8 || x + width > 1e8 || y - depth < -1e8) return null
    for (i in 6 until fields.size) if (fields[i].tableNumber() == null) return null
    val tail = payload.substring(separator + 1)
    if (hasZ) {
        // Only data rows have elevations. A missing Z is represented by one dash.
        val values = tail.split(' ', limit = 256)
        if (values.size != count - 1 || values.any { it != "-" && it.tableNumber() == null }) return null
    } else if (tail.isNotEmpty()) return null

    val op = when {
        delete -> 2
        handle != 0L -> 1
        else -> 0
    }
    val body = if (delete) byteArrayOf() else payload.toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(10 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(op.toByte()).putLong(handle).put(color.toByte()).put(body).array()
}

private fun String.tableNumber(): Double? {
    if (any { it !in '0'..'9' && it !in "-+.Ee" }) return null
    return toDoubleOrNull()?.takeIf { it in -1e8..1e8 }
}
