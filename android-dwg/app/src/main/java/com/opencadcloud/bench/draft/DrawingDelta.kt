package com.opencadcloud.bench

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

/** Negotiated only for versioned DWGs. Unchanged blocks are references into the named base. */
internal class DrawingDelta private constructor(
    private val indices: IntArray,
    private val digest: ByteArray,
    private val size: Long,
    val wireSize: Long,
) {
    fun write(source: File, output: OutputStream, check: () -> Unit, progress: (Int) -> Unit) {
        val stream = DataOutputStream(output)
        stream.write(digest)
        indices.forEach { stream.writeInt(it) }
        val buffer = ByteArray(BLOCK)
        source.inputStream().use { input ->
            val reader = DataInputStream(input)
            for ((i, index) in indices.withIndex()) {
                check()
                val length = minOf(BLOCK.toLong(), size - i.toLong()*BLOCK).toInt()
                reader.readFully(buffer, 0, length)
                if (index == -1) stream.write(buffer, 0, length)
                progress((i+1)*99/indices.size)
            }
        }
    }

    companion object {
        const val BLOCK = 65536
        fun plan(source: File, hashes: List<String>, check: () -> Unit): DrawingDelta? {
            val size = source.length()
            if (size !in BLOCK.toLong()..(1024L*BLOCK) || hashes.size !in 1..1024) return null
            val lookup = hashes.withIndex().associate { it.value to it.index }
            val indices = IntArray(((size+BLOCK-1)/BLOCK).toInt())
            val all = MessageDigest.getInstance("SHA-256")
            val part = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BLOCK)
            var wire = 32L + indices.size*4
            DataInputStream(source.inputStream()).use { input ->
                for (i in indices.indices) {
                    check()
                    val length = minOf(BLOCK.toLong(), size - i.toLong()*BLOCK).toInt()
                    input.readFully(buffer, 0, length)
                    all.update(buffer, 0, length)
                    part.update(buffer, 0, length)
                    val hash = java.math.BigInteger(1, part.digest()).toString(16).padStart(64, '0')
                    indices[i] = lookup[hash] ?: -1
                    if (indices[i] == -1) wire += length
                }
            }
            return if (wire < size*9/10) DrawingDelta(indices, all.digest(), size, wire) else null
        }
    }
}
