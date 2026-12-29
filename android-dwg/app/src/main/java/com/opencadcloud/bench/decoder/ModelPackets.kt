package com.opencadcloud.bench

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest

/** One process-local, anonymous packet. No source URI, account, scene or edit capability. */
internal object ModelPackets {
    private const val LIMIT = 4 * 1024 * 1024
    private const val DIGEST = 32
    private const val HEADER = 32 // Format tag and seven compact edit limits.
    private const val FORMAT = 0x4f434301

    private fun digest(header: ByteArray, packet: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update(header) }.digest(packet)
    private var entry: Pair<String, ParcelFileDescriptor>? = null
    private var epoch = 0L

    @Synchronized fun clear() {
        epoch++
        runCatching { entry?.second?.close() }
        entry = null
    }

    @Synchronized fun writer(hash: String) = Job(hash, true, epoch)
    @Synchronized fun reader(hash: String) = if (entry?.first == hash) Job(hash, false, epoch) else null

    class Job(private val key: String, private val writing: Boolean, private val generation: Long) :
        IModelPacket.Stub(), Closeable {
        private var closed = false
        private var pending: ParcelFileDescriptor? = null
        private var length = 0

        @Synchronized override fun open(hash: String, bytes: Int): ParcelFileDescriptor? {
            if (closed || hash != key) return null
            closed = true
            synchronized(ModelPackets) {
                if (generation != epoch) return null
                if (!writing) {
                    if (bytes != 0) return null
                    val cached = entry?.takeIf { it.first == key } ?: return null
                    return ParcelFileDescriptor.dup(cached.second.fileDescriptor)
                }
                if (bytes !in 1..LIMIT) return null
                val fd = NativeEngine.memoryFile()
                if (fd < 0) return null
                val file = ParcelFileDescriptor.adoptFd(fd)
                pending = file
                length = bytes + DIGEST
                if (!NativeEngine.limitModelPacket(fd, length)) {
                    close()
                    return null
                }
                return ParcelFileDescriptor.dup(file.fileDescriptor)
            }
        }

        @Synchronized fun retire() { closed = true }

        // The foreground renderer must accept the scene before it can seed layer jobs.
        @Synchronized fun publish(): Boolean {
            val file = pending ?: return false
            if (!NativeEngine.sealMemory(file.fd) || file.statSize != length.toLong()) return false
            // Binder duplicates share the offset. The writer must have finished both writes.
            if (runCatching { Os.lseek(file.fileDescriptor, 0L, android.system.OsConstants.SEEK_CUR) }
                    .getOrNull() != length.toLong()) return false
            synchronized(ModelPackets) {
                if (generation != epoch) return false
                clear()
                entry = key to file
                pending = null
                return true
            }
        }

        @Synchronized override fun close() {
            closed = true
            runCatching { pending?.close() }
            pending = null
        }
    }

    // Isolated reader only. Descriptor offsets can be shared by concurrent layer jobs.
    fun read(source: IModelPacket, hash: String, editBudget: IntArray): ByteArray? = try {
        source.open(hash, 0)?.use { fd ->
            val length = fd.statSize
            if (length !in (DIGEST + HEADER + 1L)..(LIMIT + DIGEST.toLong())) return null
            fun bytes(start: Int, size: Int): ByteArray {
                val data = ByteArray(size)
                var at = 0
                while (at < size) {
                    val n = Os.pread(fd.fileDescriptor, data, at, size - at, (start + at).toLong())
                    check(n > 0)
                    at += n
                }
                return data
            }
            val expected = bytes(0, DIGEST)
            val header = bytes(DIGEST, HEADER)
            val fields = ByteBuffer.wrap(header)
            if (fields.int != FORMAT || editBudget.size != 7) return null
            val values = IntArray(7) { fields.int }
            if (!values.all { it == -1 } && (values[0] !in 0..1 || values[1] !in 0..8192 ||
                values[2] !in 0..8192 || values[3] !in 0..128 || values[4] !in 0..1 ||
                values[5] !in 0..1024 || values[6] !in 0..819)) return null
            val packet = bytes(DIGEST + HEADER, length.toInt() - DIGEST - HEADER)
            if (!MessageDigest.isEqual(expected, digest(header, packet))) return null
            values.copyInto(editBudget)
            packet
        }
    } catch (_: Exception) { null }

    fun write(target: IModelPacket, hash: String, packet: ByteArray, editBudget: IntArray) {
        if (packet.size !in 1..(LIMIT - HEADER) || editBudget.size != 7) return
        try {
            val header = ByteBuffer.allocate(HEADER).apply {
                putInt(FORMAT)
                editBudget.forEach { putInt(it) }
            }.array()
            val fd = target.open(hash, HEADER + packet.size) ?: return
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use {
                it.write(digest(header, packet))
                it.write(header)
                it.write(packet)
            }
        } catch (_: Exception) {
            // Optional. A partial descriptor cannot be published.
        }
    }
}
