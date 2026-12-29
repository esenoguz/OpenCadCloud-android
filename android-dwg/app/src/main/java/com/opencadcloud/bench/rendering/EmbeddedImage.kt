package com.opencadcloud.bench

import java.io.File

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class EmbeddedImage(
    val width: Int,
    val height: Int,
    val vertices: ByteBuffer,
    val pixels: ByteBuffer,
) {
    companion object {
        fun read(file: File, source: SceneInput? = null): List<EmbeddedImage> {
            if (source == null && !file.isFile) return emptyList()
            return (source ?: SceneInput()).reader(file).use { f ->
                fun integer() = Integer.reverseBytes(f.readInt())
                require(integer() == 0x43474931)
                val count = integer()
                require(count in 0..100000)
                val result =
                    List(count) {
                        val w = integer()
                        val h = integer()
                        val n = integer()
                        require(
                            w > 0 &&
                                h > 0 &&
                                w.toLong() * h <= 32L * 1024 * 1024 &&
                                n >= 0 &&
                                n % 3 == 0
                        )
                        val size = n.toLong() * 16
                        val pixelSize = w.toLong() * h * 4
                        require(
                            size < Int.MAX_VALUE && size + pixelSize <= f.length() - f.filePointer
                        )
                        val v =
                            if (size == 0L) ByteBuffer.allocateDirect(0)
                            else
                                f.channel
                                    .map(FileChannel.MapMode.READ_ONLY, f.filePointer, size)
                                    .order(ByteOrder.nativeOrder())
                        f.seek(f.filePointer + size)
                        val pixels =
                            f.channel.map(FileChannel.MapMode.READ_ONLY, f.filePointer, pixelSize)
                        f.seek(f.filePointer + pixelSize)
                        EmbeddedImage(w, h, v, pixels)
                    }
                require(f.filePointer == f.length())
                result
            }
        }
    }
}
