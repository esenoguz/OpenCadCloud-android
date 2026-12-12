package com.opencadcloud.independent

import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Development-only scoped presentation bridge; library loading belongs to host. */
object NativeMtextBridge {
    data class Run(val text: String, val width: Float, val height: Float, val tracking: Float,
                   val color: Int, val bold: Boolean, val italic: Boolean)
    @JvmStatic fun parse(text: String, baseHeight: Float = 1f, cancellation: AtomicBoolean? = null): List<Run> {
        require(text.length <= 8192 && baseHeight.isFinite())
        if (cancellation?.get() == true) throw CancellationException("MTEXT parsing cancelled")
        return Collections.unmodifiableList(parseNative(text, baseHeight, cancellation).toList())
    }
    @JvmStatic private external fun parseNative(text: String, baseHeight: Float, cancellation: AtomicBoolean?): Array<Run>
}
