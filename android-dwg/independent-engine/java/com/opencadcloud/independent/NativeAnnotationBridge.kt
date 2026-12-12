package com.opencadcloud.independent

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Synchronous isolated-worker bridge. Caller loads the library and supplies
 * authorized immutable bytes. No paths or publication authority cross JNI.
 * Text bytes use standard UTF-8, not JNI modified UTF-8.
 */
object NativeAnnotationBridge {
    // Constructor descriptor ([BJJJJ)V and public fields are consumed by JNI.
    class Creation private constructor(
        @JvmField val candidate: ByteArray,
        @JvmField val cloud: Long,
        @JvmField val note: Long,
        @JvmField val block: Long,
        @JvmField val insert: Long
    )

    /** Style zero resolves source-header TEXTSTYLE; positive values select an existing style. */
    @JvmStatic @Throws(IOException::class)
    external fun create(source: ByteArray?, note: ByteArray?, style: Long, createdAt: Long,
                        x: Double, y: Double, width: Double, height: Double, color: Int,
                        outputBudget: Int, cancellation: AtomicBoolean?): Creation

    @JvmStatic @Throws(IOException::class)
    external fun list(source: ByteArray?, outputBudget: Int, resultBudget: Int,
                      cancellation: AtomicBoolean?): ByteArray

    @JvmStatic @Throws(IOException::class)
    external fun update(source: ByteArray?, cloud: Long, note: ByteArray?,
                        x: Double, y: Double, width: Double, height: Double, color: Int,
                        outputBudget: Int, cancellation: AtomicBoolean?): ByteArray

    @JvmStatic @Throws(IOException::class)
    external fun delete(source: ByteArray?, cloud: Long, outputBudget: Int,
                        cancellation: AtomicBoolean?): ByteArray
}
