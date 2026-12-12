package com.opencadcloud.independent

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Synchronous worker boundary: capture, native operation, stage, source recheck.
 * A receipt remains subject to controller authorization and commit.
 * Callbacks are trusted worker code with scoped broker capabilities.
 */
object AnnotationTransaction {
    fun interface Source {
        @Throws(IOException::class)
        fun open(): InputStream?
    }

    fun interface Operation {
        @Throws(IOException::class)
        fun apply(input: AnnotationInput, cancellation: AtomicBoolean?): ByteArray?
    }

    @JvmStatic
    @Throws(IOException::class)
    fun execute(
        source: Source?, expectedSize: Long, expectedHash: ByteArray?,
        operation: Operation?, output: AnnotationOutput.Stage?, cancellation: AtomicBoolean?
    ): AnnotationOutput.Receipt {
        require(source != null && operation != null && output != null &&
            expectedSize > 0 && expectedSize <= 128L * 1024 * 1024 &&
            expectedHash != null && expectedHash.size == 32) { "Invalid annotation transaction" }
        val binding = expectedHash.clone()
        checkpoint(cancellation)
        val snapshot = AnnotationInput.capture(source.open(), expectedSize, binding, cancellation)
        val candidate = operation.apply(snapshot, cancellation)
        val receipt = AnnotationOutput.stage(candidate, output, cancellation)
        AnnotationInput.verify(source.open(), expectedSize, binding, cancellation)
        checkpoint(cancellation)
        return receipt
    }

    private fun checkpoint(cancellation: AtomicBoolean?) {
        if (cancellation?.get() == true) throw CancellationException("Annotation transaction cancelled")
    }
}
