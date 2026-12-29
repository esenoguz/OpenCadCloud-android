package com.opencadcloud.independent

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Hash-bound bytes from an authorized stream. This proves content identity,
 * not font format validity, purpose, glyph coverage or redistribution rights.
 * No path lookup, font registration, network access or source writes.
 */
class FontInput private constructor(private val bytes: ByteArray, private val digest: ByteArray) {
    val size: Int get() = bytes.size
    fun sha256(): ByteArray = digest.clone()
    /** Defensive copy for a bounded decoder; caller must budget the extra copy. */
    fun copyBytes(): ByteArray = bytes.clone()

    /** Copies at most count bytes without allocating a full-font copy or retaining output.
     * Returns zero at EOF. Invalid ranges and pre-existing cancellation leave output intact.
     * Concurrent readers may use distinct output buffers; no shared cursor is maintained.
     */
    fun readAt(position: Long, output: ByteArray, offset: Int, count: Int,
               cancellation: AtomicBoolean? = null): Int {
        require(position >= 0 && position <= bytes.size.toLong()) { "Invalid font position" }
        require(offset >= 0 && count >= 0 && offset <= output.size &&
            count <= output.size - offset) { "Invalid font output range" }
        checkpoint(cancellation)
        val length = minOf(count, bytes.size - position.toInt())
        bytes.copyInto(output, offset, position.toInt(), position.toInt() + length)
        return length
    }

    companion object {
        const val MAX_BYTES: Long = 64L * 1024 * 1024

        private fun checkpoint(cancellation: AtomicBoolean?) {
            if (cancellation?.get() == true) throw CancellationException("Font input cancelled")
        }

        /** Takes ownership of stream and closes it on success and all failures. */
        @JvmStatic @Throws(IOException::class)
        fun capture(stream: InputStream?, expectedSize: Long, expectedSha256: ByteArray?,
                    cancellation: AtomicBoolean? = null): FontInput =
            requireNotNull(stream) { "Missing font capability" }.use { input ->
                require(expectedSize > 0 && expectedSize <= MAX_BYTES &&
                    expectedSha256 != null && expectedSha256.size == 32) { "Invalid font binding" }
                val expected = expectedSha256.clone()
                checkpoint(cancellation)
                val hash = MessageDigest.getInstance("SHA-256")
                val bytes = ByteArray(expectedSize.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    checkpoint(cancellation)
                    val requested = minOf(65536, bytes.size - offset)
                    val count = input.read(bytes, offset, requested)
                    if (count <= 0 || count > requested) throw IOException("Incomplete font snapshot")
                    hash.update(bytes, offset, count)
                    offset += count
                }
                checkpoint(cancellation)
                if (input.read() != -1) throw IOException("Font size changed")
                val actual = hash.digest()
                if (!MessageDigest.isEqual(expected, actual)) throw IOException("Font hash changed")
                checkpoint(cancellation)
                FontInput(bytes, actual)
            }
    }
}
