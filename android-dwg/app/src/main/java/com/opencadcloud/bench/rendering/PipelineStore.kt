package com.opencadcloud.bench

import java.io.File
import java.util.zip.CRC32

/** Driver data only. The native reader verifies the device and pipeline UUID. */
internal object PipelineStore {
    private const val name = "occ-vulkan-v1.bin"
    private const val limit = 4 * 1024 * 1024

    @Synchronized fun read(dir: File): ByteArray? = runCatching {
        val file = File(dir, name)
        if (file.length() !in 40L..(limit + 8L)) return null
        java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            val expected = input.readLong()
            ByteArray(file.length().toInt() - 8).also {
                input.readFully(it)
                if (CRC32().apply { update(it) }.value != expected) return null
            }
        }
    }.getOrNull()

    @Synchronized fun write(dir: File, bytes: ByteArray) {
        if (bytes.size !in 32..limit) return
        runCatching {
            val tmp = File(dir, "$name.tmp")
            java.io.DataOutputStream(tmp.outputStream().buffered()).use {
                it.writeLong(CRC32().apply { update(bytes) }.value)
                it.write(bytes)
            }
            tmp.renameTo(File(dir, name))
        }
    }
}
