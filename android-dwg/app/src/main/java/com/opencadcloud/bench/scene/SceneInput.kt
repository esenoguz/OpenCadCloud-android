package com.opencadcloud.bench

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream

/** One seekable view for regular files and anonymous Linux memory files. */
class SceneInput(private val open: (File) -> FileInputStream = { it.inputStream() }) {
    class Reader(source: FileInputStream) : DataInputStream(source) {
        val channel = source.channel
        val filePointer get() = channel.position()
        fun seek(at: Long) { channel.position(at) }
        fun length() = channel.size()
    }

    fun reader(file: File) = Reader(open(file))

    fun bytes(file: File, expected: Long? = null): ByteArray = reader(file).use {
        val size = it.length()
        require(size in 0L..(Int.MAX_VALUE - 8L) && (expected == null || expected == size))
        ByteArray(size.toInt()).also { bytes -> it.readFully(bytes) }
    }
}
