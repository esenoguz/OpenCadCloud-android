package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

private object SectionCrc {
    val enabled = try {
        System.loadLibrary("cgretained")
        supported()
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    private external fun supported(): Boolean
    external fun update(seed: Int, buffer: ByteBuffer, length: Int): Long
}

/**
 * Commit record for a versioned, externally mapped scene. No path is read from
 * the record. The app owns the directory and only the isolated decoder writes
 * section data. Checksums detect accidental damage, not malicious replacement.
 */
internal class SceneDirectory(private val root: File, private val key: String) {
    init {
        require(key.matches(Regex("[0-9a-f]{64}")))
    }

    private val record = File(root, "$key.occ")
    private val tree = File(root, "$key.bvh")
    private val sections = listOf("", ".tileindex", ".fillorder", ".blocks", ".snap",
        ".fill", ".images", ".tiles").map { File(root, "$key.scene$it") } + tree

    internal fun retainedFiles() = sections + record

    private fun regular(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun invalidate() {
        Files.deleteIfExists(record.toPath())
    }

    /** Called on the serial worker after a failed decoder job, before retry. */
    fun discardIncomplete() {
        if (!Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val scratch = listOf(".raw", ".phase", ".preview", ".visible", ".visiblefill", ".coarse", ".fine")
        val files = sections + sections.map { File(it.path + ".part") } +
            scratch.map { File(root, "$key.scene$it") }
        files.filter(::regular).forEach { it.delete() }
    }

    fun readTree(): ByteBuffer? = try {
        if (!regular(tree)) null else tree.inputStream().channel.use {
            val size = it.size()
            if (size !in 1..SnapIndex.MAX_INDEX_BYTES) null
            else it.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, size)
        }
    } catch (_: IOException) {
        null
    }

    // The grid and tree share one bounded section. Either can fall back to rebuilding.
    // Failures here must never invalidate the drawing already on screen.
    fun writeTree(snaps: SnapIndex): Boolean = try {
        Files.deleteIfExists(tree.toPath())
        Files.newOutputStream(tree.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW)
            .buffered(65536).let { DataOutputStream(it) }.use { snaps.writeTree(it) }
        true
    } catch (_: IOException) {
        false
    }

    private fun checksum(file: File, size: Long, scratch: ByteArray, active: () -> Boolean): Int {
        val crc = CRC32()
        file.inputStream().use { input ->
            var remaining = size
            while (remaining > 0) {
                if (!active()) throw IOException("Stale scene")
                val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (n <= 0) throw IOException("Incomplete section")
                crc.update(scratch, 0, n)
                remaining -= n
            }
            require(input.read() == -1)
        }
        return crc.value.toInt()
    }

    // A read or commit owns its buffers. Both ranges finish before the next section starts.
    private class ChecksumBuffers(maxSize: Long = 256L * 1024, val allowParallel: Boolean = true) {
        val scratch = ByteArray(maxSize.coerceIn(1L, 256L * 1024).toInt())
        val first by lazy { ByteBuffer.allocateDirect(scratch.size) }
        val second by lazy { ByteBuffer.allocateDirect(scratch.size) }
    }

    private fun sectionChecksum(file: File, size: Long, buffers: ChecksumBuffers, active: () -> Boolean): Int {
        val parallel = buffers.allowParallel && size >= 64L * 1024 * 1024 && Runtime.getRuntime().availableProcessors() >= 4
        // Medium sections can use the same hardware CRC without starting a worker.
        if (!parallel && (size < 1024L * 1024 || !SectionCrc.enabled)) {
            return checksum(file, size, buffers.scratch, active)
        }
        return try {
            channelChecksum(file, size, buffers.first, if (parallel) buffers.second else null, active)
        } catch (_: OutOfMemoryError) {
            // Direct allocation or thread startup can fail. Both ranges have stopped here.
            checksum(file, size, buffers.scratch, active)
        }
    }

    // Use independent positions on the same descriptor. Joining before close
    // also prevents a cancelled verification from racing cache replacement.
    internal fun parallelChecksum(file: File, size: Long, active: () -> Boolean): Int {
        val buffers = ChecksumBuffers(size)
        return channelChecksum(file, size, buffers.first, buffers.second, active)
    }

    private fun channelChecksum(
        file: File, size: Long, headBuffer: ByteBuffer, tailBuffer: ByteBuffer?, active: () -> Boolean,
    ): Int =
        file.inputStream().channel.use { channel ->
            fun range(start: Long, end: Long, buffer: ByteBuffer): Int {
                val crc = if (SectionCrc.enabled) null else CRC32()
                var running = 0
                var offset = start
                while (offset < end) {
                    if (!active()) throw IOException("Stale scene")
                    buffer.clear()
                    buffer.limit(minOf(end - offset, buffer.capacity().toLong()).toInt())
                    val n = channel.read(buffer, offset)
                    if (n <= 0) throw IOException("Incomplete section")
                    buffer.flip()
                    if (crc != null) crc.update(buffer) else {
                        val value = SectionCrc.update(running, buffer, n)
                        if (value < 0) throw IOException("Invalid section buffer")
                        running = value.toInt()
                    }
                    offset += n
                }
                return crc?.value?.toInt() ?: running
            }
            fun checkEnd() {
                require(channel.size() == size && channel.read(ByteBuffer.allocate(1), size) == -1)
            }
            if (tailBuffer == null) return@use range(0, size, headBuffer).also { checkEnd() }
            val middle = size / 2
            val tail = java.util.concurrent.FutureTask { range(middle, size, tailBuffer) }
            val worker = Thread(tail, "SceneCRC").apply { start() }
            val first = try {
                range(0, middle, headBuffer)
            } finally {
                var interrupted = false
                while (worker.isAlive) {
                    try { worker.join() } catch (_: InterruptedException) { interrupted = true }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            val second = try {
                tail.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                when (val cause = e.cause) {
                    is Error -> throw cause
                    else -> throw IOException("Section verification failed", cause)
                }
            }
            checkEnd()
            combine(first, second, size - middle)
        }

    // Apply the reflected CRC-32 zero-byte operator by repeated squaring.
    // The suffix CRC already includes the standard initial and final XOR.
    private fun combine(first: Int, second: Int, length: Long): Int {
        var matrix = IntArray(32) { index ->
            var word = 1 shl index
            repeat(8) { word = (word ushr 1) xor if (word and 1 == 0) 0 else 0xedb88320.toInt() }
            word
        }
        fun apply(value: Int): Int {
            var bits = value
            var result = 0
            while (bits != 0) {
                result = result xor matrix[Integer.numberOfTrailingZeros(bits)]
                bits = bits and (bits - 1)
            }
            return result
        }
        var crc = first
        var remaining = length
        while (remaining > 0) {
            if (remaining and 1L != 0L) crc = apply(crc)
            remaining = remaining ushr 1
            if (remaining > 0) matrix = IntArray(32) { apply(matrix[it]) }
        }
        return crc xor second
    }

    private fun crc(bytes: ByteArray, length: Int) =
        CRC32().apply { update(bytes, 0, length) }.value.toInt()

    /** Run on the serialized scene worker after handing the frame to the renderer. */
    var snapChecksum: Long? = null
        private set

    fun commit(metadata: String, active: () -> Boolean): Boolean = try {
        val json = metadata.toByteArray()
        require(json.size in 1..MAX_METADATA)
        // Publishing the cache shares memory bandwidth with the first GPU
        // upload. Reserve the second checksum worker for cache reads.
        val buffers = ChecksumBuffers(allowParallel = false)
        val bytes = ByteArrayOutputStream(json.size + 1024)
        val checksum = CRC32()
        val out = DataOutputStream(java.util.zip.CheckedOutputStream(bytes, checksum))
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeUTF(root.name)
        out.writeUTF(key)
        out.writeInt(sections.size)
        for (file in sections) {
            require(regular(file))
            val size = file.length()
            out.writeLong(size)
            val sum = sectionChecksum(file, size, buffers, active)
            if (file.name.endsWith(".snap")) snapChecksum = sum.toLong() and 0xffffffffL
            out.writeInt(sum)
        }
        out.writeInt(json.size)
        out.write(json)
        out.writeInt(checksum.value.toInt())
        val part = File.createTempFile("$key.occ-", ".part", root)
        try {
            part.outputStream().use { bytes.writeTo(it) }
            if (!active()) throw IOException("Stale scene")
            Files.move(part.toPath(), record.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            true
        } finally {
            part.delete()
        }
    } catch (_: IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /** Verify lengths first so an incompatible or incomplete scene is a cheap miss. */
    fun read(active: () -> Boolean): String? {
        if (!regular(record)) return null
        return try {
            val size = record.length()
            require(size in 4L..(MAX_METADATA + 1024L))
            val bytes = ByteArray(size.toInt())
            record.inputStream().use {
                java.io.DataInputStream(it).readFully(bytes)
                require(it.read() == -1)
            }
            val limit = bytes.size - 4
            require(ByteBuffer.wrap(bytes).getInt(limit) == crc(bytes, limit))
            val input = java.io.DataInputStream(bytes.inputStream(0, limit))
            require(input.readInt() == MAGIC && input.readInt() == VERSION)
            require(input.readUTF() == root.name && input.readUTF() == key)
            require(input.readInt() == sections.size)
            val sizes = LongArray(sections.size)
            val sums = IntArray(sections.size)
            sections.forEachIndexed { i, file ->
                sizes[i] = input.readLong()
                sums[i] = input.readInt()
                require(regular(file) && file.length() == sizes[i])
            }
            val length = input.readInt()
            require(length in 1..MAX_METADATA && input.available() == length)
            val buffers = ChecksumBuffers(sizes.maxOrNull() ?: 0L)
            sections.forEachIndexed { i, file ->
                val sum = sectionChecksum(file, sizes[i], buffers, active)
                require(sum == sums[i])
                if (file.name.endsWith(".snap")) snapChecksum = sum.toLong() and 0xffffffffL
            }
            String(bytes, limit - length, length, Charsets.UTF_8)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val MAGIC = 0x4f434353 // OCCS
        const val VERSION = 5
        const val MAX_METADATA = 1024 * 1024
    }
}
