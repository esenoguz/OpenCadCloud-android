package com.opencadcloud.bench

/** Source chunks bound preparation; resident shared fills can be submitted as a whole mesh. */
internal object GpuPageLayout {
    const val VERTICES = 32766
    const val WHOLE_FILL_BYTES = 8 * 1024 * 1024

    fun vertices(bytes: Int, stride: Int, sharedFill: Boolean): Int =
        if (sharedFill && bytes in stride..WHOLE_FILL_BYTES) bytes / stride else VERTICES
}
