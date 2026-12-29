package com.opencadcloud.independent

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Immutable authorized snapshot. Capture owns/closes its stream on every path.
 * Hash equality is a job binding, never file publication authority.
 */
class AnnotationInput private constructor(private val bytes: ByteArray) {
    companion object {
        private fun checkpoint(cancel: AtomicBoolean?) {
            if (cancel?.get() == true) throw CancellationException("Annotation input cancelled")
        }

        private fun digest(): MessageDigest = try { MessageDigest.getInstance("SHA-256") }
        catch (unavailable: NoSuchAlgorithmException) {
            throw IllegalStateException("SHA-256 unavailable", unavailable)
        }

        /** Streaming recheck avoids retaining a second full snapshot. */
        @JvmStatic @Throws(IOException::class)
        fun verify(stream: InputStream?, expectedSize: Long, expectedSha256: ByteArray?,
                   cancellation: AtomicBoolean?) {
            requireNotNull(stream) { "Missing source capability" }.use { input ->
                require(expectedSize > 0 && expectedSize <= 128L * 1024 * 1024 &&
                    expectedSha256 != null && expectedSha256.size == 32) { "Invalid source binding" }
                val expected = expectedSha256.clone()
                checkpoint(cancellation)
                val digest = digest()
                val buffer = ByteArray(65536)
                var remaining = expectedSize
                while (remaining > 0) {
                    checkpoint(cancellation)
                    val requested = minOf(buffer.size.toLong(), remaining).toInt()
                    val count = input.read(buffer, 0, requested)
                    if (count <= 0 || count > requested) throw IOException("Incomplete source recheck")
                    digest.update(buffer, 0, count)
                    remaining -= count
                }
                checkpoint(cancellation)
                if (input.read() != -1 || !MessageDigest.isEqual(expected, digest.digest()))
                    throw IOException("Source changed during job")
                checkpoint(cancellation)
            }
        }

        @JvmStatic @Throws(IOException::class)
        fun capture(stream: InputStream?, expectedSize: Long, expectedSha256: ByteArray?,
                    cancellation: AtomicBoolean?): AnnotationInput =
            requireNotNull(stream) { "Missing source capability" }.use { input ->
                require(expectedSize > 0 && expectedSize <= 128L * 1024 * 1024 &&
                    expectedSha256 != null && expectedSha256.size == 32) { "Invalid source binding" }
                checkpoint(cancellation)
                val expected = expectedSha256.clone()
                val digest = digest()
                val bytes = ByteArray(expectedSize.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    checkpoint(cancellation)
                    val requested = minOf(65536, bytes.size - offset)
                    val count = input.read(bytes, offset, requested)
                    if (count <= 0 || count > requested) throw IOException("Incomplete source snapshot")
                    digest.update(bytes, offset, count)
                    offset += count
                }
                checkpoint(cancellation)
                if (input.read() != -1) throw IOException("Source size changed")
                if (!MessageDigest.isEqual(expected, digest.digest())) throw IOException("Source hash changed")
                checkpoint(cancellation)
                AnnotationInput(bytes)
            }
    }

    @Throws(IOException::class)
    fun list(outputBudget: Int, resultBudget: Int, cancellation: AtomicBoolean?): ByteArray =
        NativeAnnotationBridge.list(bytes, outputBudget, resultBudget, cancellation)

    @Throws(IOException::class)
    fun update(cloud: Long, note: ByteArray?, x: Double, y: Double, width: Double, height: Double,
               color: Int, outputBudget: Int, cancellation: AtomicBoolean?): ByteArray =
        NativeAnnotationBridge.update(bytes, cloud, note, x, y, width, height, color, outputBudget, cancellation)

    @Throws(IOException::class)
    fun delete(cloud: Long, outputBudget: Int, cancellation: AtomicBoolean?): ByteArray =
        NativeAnnotationBridge.delete(bytes, cloud, outputBudget, cancellation)

    @Throws(IOException::class)
    fun create(note: ByteArray?, style: Long, createdAt: Long, x: Double, y: Double,
               width: Double, height: Double, color: Int, outputBudget: Int,
               cancellation: AtomicBoolean?): NativeAnnotationBridge.Creation =
        NativeAnnotationBridge.create(bytes, note, style, createdAt, x, y, width, height,
            color, outputBudget, cancellation)
}
