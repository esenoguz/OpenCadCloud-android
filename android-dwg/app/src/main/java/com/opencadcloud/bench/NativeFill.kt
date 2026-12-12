package com.opencadcloud.bench

import java.nio.ByteBuffer

object NativeFill {
    init {
        System.loadLibrary(if (BuildConfig.ACADSHARP_READER) "cgrenderpack" else "opencadcloud")
    }

    external fun pack(
        source: ByteBuffer,
        offset: Int,
        count: Int,
        positions: ByteBuffer,
        colors: ByteBuffer,
        destination: Int,
    )

    external fun repeat(buffer: ByteBuffer, at: Int, count: Int, value: Int)
}
