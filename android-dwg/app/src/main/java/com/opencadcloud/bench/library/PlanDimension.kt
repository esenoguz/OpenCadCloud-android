package com.opencadcloud.bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal fun DrawingSaveRequest.planDimension(): ByteArray? {
    if (!drawing || savedText || batch.isNotEmpty() || submitted.isNotEmpty()) return null
    return encodePlanDimension(note, color, handle, delete)
}

internal fun encodePlanDimension(payload: String, color: Int, handle: Long, delete: Boolean): ByteArray? {
    if (handle < 0L || (delete && handle == 0L) || color !in markupPalette ||
        payload.length > 256 || !payload.endsWith('\n')) return null
    // Deleting a saved dimension still supplies the original three-point command.
    // Validate it before omitting the body from the packet.
    val fields = payload.dropLast(1).split(' ')
    if (fields.size != 10 || fields[1] != "0" || fields[3] != "3") return null
    val linear = fields[0] == DraftTool.LINEAR.ordinal.toString()
    if (!linear && fields[0] != DraftTool.ALIGNED.ordinal.toString()) return null
    val height = fields[2].dimensionNumber() ?: return null
    if (height <= 0.0) return null
    val xy = DoubleArray(6) { fields[it + 4].dimensionNumber() ?: return null }
    val (ax, ay, bx, by) = xy
    if (ax == bx && ay == by) return null
    if (linear) {
        // The native writer determines the projection from the third point.
        val vertical = abs(xy[4] - (ax + bx) / 2) > abs(xy[5] - (ay + by) / 2)
        if ((vertical && ay == by) || (!vertical && ax == bx)) return null
    }

    val op = when {
        delete -> 2
        handle != 0L -> 1
        else -> 0
    }
    val body = if (delete) byteArrayOf() else payload.toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(10 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        .put(op.toByte()).putLong(handle).put(color.toByte()).put(body).array()
}

private fun String.dimensionNumber(): Double? {
    if (any { it !in '0'..'9' && it !in "-+.Ee" }) return null
    return toDoubleOrNull()?.takeIf { it in -1e8..1e8 }
}
