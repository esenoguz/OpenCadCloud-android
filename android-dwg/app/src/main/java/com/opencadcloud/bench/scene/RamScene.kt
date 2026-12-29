package com.opencadcloud.bench

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Per-open volatile namespace. No named disk files are created.
 * The isolated reader receives descriptors after the usual capability check.
 * Read-only mappings keep their pages alive after the last descriptor closes.
 */
internal class RamScene : Closeable {
    internal var inputBudget = 0L
    private val files = HashMap<String, ParcelFileDescriptor>()
    private val anonymous = ArrayList<ParcelFileDescriptor>()
    private var closed = false
    private var highWater = 0L
    private var opens = 0

    private fun create(): ParcelFileDescriptor {
        check(!closed)
        if (files.size + anonymous.size >= 64) throw IOException("RAM çalışma alanı sınırı aşıldı.")
        val fd = NativeEngine.memoryFile()
        if (fd < 0) throw IOException("RAM çalışma alanı açılamadı.")
        return ParcelFileDescriptor.adoptFd(fd)
    }

    @Synchronized fun output(name: File): java.io.FileOutputStream {
        val file = create()
        files.put(name.canonicalPath, file)?.close()
        return ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(file.fileDescriptor))
    }

    @Synchronized fun seal(name: File) {
        val fd = files.getValue(name.canonicalPath)
        check(NativeEngine.sealMemory(fd.fd)) { "RAM kopyası korunamadı." }
    }

    @Synchronized fun input(name: File): java.io.FileInputStream =
        ParcelFileDescriptor.AutoCloseInputStream(open(name, OsConstants.O_RDONLY))

    @Synchronized fun open(name: File, flags: Int): ParcelFileDescriptor {
        check(!closed)
        val old = files[name.canonicalPath]
        if (old == null && flags and OsConstants.O_CREAT == 0) throw IllegalArgumentException("Missing memory section")
        // Replace rather than truncate a mapping still held by an earlier reader.
        val file = if (old == null || flags and OsConstants.O_TRUNC != 0) {
            create().also { files.put(name.canonicalPath, it)?.close() }
        } else old
        val seek = if (flags and OsConstants.O_APPEND != 0) OsConstants.SEEK_END else OsConstants.SEEK_SET
        Os.lseek(file.fileDescriptor, 0L, seek)
        opens++
        return ParcelFileDescriptor.dup(file.fileDescriptor)
    }

    @Synchronized fun temporary(): ParcelFileDescriptor {
        val file = create()
        anonymous.add(file)
        return ParcelFileDescriptor.dup(file.fileDescriptor)
    }

    @Synchronized fun size(name: File) = files[name.canonicalPath]?.statSize ?: -1L

    @Synchronized fun alter(source: File, destination: File?): Int {
        val file = files.remove(source.canonicalPath)
            ?: return if (destination == null) 0 else -OsConstants.ENOENT
        if (destination == null) file.close()
        else files.put(destination.canonicalPath, file)?.close()
        return 0
    }

    @Synchronized fun usedBytes(): Long {
        // Count only materialized pages of sparse arena backing.
        val bytes = (files.values + anonymous).sumOf { Os.fstat(it.fileDescriptor).st_blocks * 512L }
        highWater = maxOf(highWater, bytes)
        return bytes
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        (files.values + anonymous).forEach { runCatching { it.close() } }
        files.clear()
        anonymous.clear()
        if (!BuildConfig.PRODUCTION) android.util.Log.i("OccRam", "closed opens=$opens peakBytes=$highWater")
    }
}
