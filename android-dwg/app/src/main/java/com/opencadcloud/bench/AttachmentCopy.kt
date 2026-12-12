package com.opencadcloud.bench

import java.io.InputStream
import java.io.OutputStream

/** Enforce the existing upload ceiling before allocating disk space. */
internal object AttachmentCopy {
    const val MAX_BYTES = 200L * 1024 * 1024
    const val LIMIT_MESSAGE = "Ek dosya 200 MB cihaz sınırını aşıyor."

    fun copy(source: InputStream, target: OutputStream, limit: Long = MAX_BYTES): Long {
        require(limit in 0 until Long.MAX_VALUE)
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count =
                source.read(buffer, 0, minOf(buffer.size.toLong(), limit - total + 1).toInt())
            if (count < 0) return total
            if (count == 0) continue
            require(count.toLong() <= limit - total) { LIMIT_MESSAGE }
            target.write(buffer, 0, count)
            total += count
        }
    }
}
