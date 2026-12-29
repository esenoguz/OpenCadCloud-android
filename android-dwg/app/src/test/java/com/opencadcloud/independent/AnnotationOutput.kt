package com.opencadcloud.independent

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Byte-integrity staging, never semantic validation or file publication.
 * Failure may leave a disposable partial stage, never a successful receipt.
 */
object AnnotationOutput {
    interface Stage {
        @Throws(IOException::class) fun openExclusive(): OutputStream?
        @Throws(IOException::class) fun sync(output: OutputStream?)
        @Throws(IOException::class) fun openRead(): InputStream?
    }

    class Receipt private constructor(@JvmField val size: Long, hash: ByteArray) {
        private val hash = hash.clone()
        fun sha256(): ByteArray = hash.clone()

        companion object {
            // Construction remains restricted to a fully verified staging operation.
            internal fun stage(candidate: ByteArray?, target: Stage?, cancellation: AtomicBoolean?): Receipt {
                require(candidate != null && candidate.isNotEmpty() && candidate.size <= 128 * 1024 * 1024 &&
                    target != null) { "Invalid annotation stage" }
                checkpoint(cancellation)
                val initial = digest()
                for (offset in candidate.indices step 65536) {
                    checkpoint(cancellation)
                    initial.update(candidate, offset, minOf(65536, candidate.size - offset))
                }
                val expected = initial.digest()
                checkpoint(cancellation)
                (target.openExclusive() ?: throw IOException("Missing output capability")).use { output ->
                    for (offset in candidate.indices step 65536) {
                        checkpoint(cancellation)
                        output.write(candidate, offset, minOf(65536, candidate.size - offset))
                    }
                    checkpoint(cancellation)
                    output.flush()
                    checkpoint(cancellation)
                    target.sync(output)
                    checkpoint(cancellation)
                }
                checkpoint(cancellation)
                val readback = digest()
                (target.openRead() ?: throw IOException("Missing staged readback")).use { input ->
                    val buffer = ByteArray(65536)
                    var remaining = candidate.size
                    while (remaining > 0) {
                        checkpoint(cancellation)
                        val requested = minOf(buffer.size, remaining)
                        val count = input.read(buffer, 0, requested)
                        if (count <= 0 || count > requested) throw IOException("Incomplete staged output")
                        readback.update(buffer, 0, count)
                        remaining -= count
                    }
                    checkpoint(cancellation)
                    if (input.read() != -1) throw IOException("Unexpected staged output suffix")
                    if (!MessageDigest.isEqual(expected, readback.digest()))
                        throw IOException("Staged output hash mismatch")
                }
                checkpoint(cancellation)
                return Receipt(candidate.size.toLong(), expected)
            }
        }
    }

    private fun checkpoint(cancel: AtomicBoolean?) {
        if (cancel?.get() == true) throw CancellationException("Annotation staging cancelled")
    }

    private fun digest(): MessageDigest = try { MessageDigest.getInstance("SHA-256") }
    catch (unavailable: NoSuchAlgorithmException) {
        throw IllegalStateException("SHA-256 unavailable", unavailable)
    }

    @JvmStatic @Throws(IOException::class)
    fun stage(candidate: ByteArray?, target: Stage?, cancellation: AtomicBoolean?): Receipt =
        Receipt.stage(candidate, target, cancellation)
}
