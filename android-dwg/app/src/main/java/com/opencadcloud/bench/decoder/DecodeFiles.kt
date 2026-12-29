package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File

internal class DrawingSpaceException : java.io.IOException("Cihazda yeterli boş alan yok.")

internal fun Throwable.isStorageFull(): Boolean =
    generateSequence(this) { it.cause }.take(8).any {
        it is DrawingSpaceException || (it is android.system.ErrnoException &&
            (it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT)) ||
            it.message?.let { msg -> "ENOSPC" in msg || "EDQUOT" in msg } == true
    }

/** Main-process capabilities: one input and this job's scene files, never account data. */
internal class DecodeFileBroker(
    context: Context, input: File, output: File, private val ram: RamScene? = null,
    outlineCache: File? = null,
) : IDecodeFiles.Stub() {
    @Volatile var storageFull = false
        private set

    // Remember the original errno before Binder maps the exception.
    private inline fun <T> disk(operation: () -> T): T = try {
        operation()
    } catch (error: Exception) {
        if (error.isStorageFull()) storageFull = true
        throw error
    }

    // Drain any in-flight file operation on the serial worker before reusing
    // the same cache key. Old Binder proxies must not reopen or rename its files.
    private var retired = false
    @Synchronized fun retire() {
        retired = true
    }

    private val policy = DecodeFilePolicy(input, output)
    private val target = policy.target
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val outlineInput = input.path + ".outlines"
    private val outlineOutput = output.path + ".outlines"
    private val outlines = outlineCache?.takeIf { ram == null }?.let {
        OutlineCache.job(context.cacheDir, it, requireNotNull(target.parentFile))
    }

    // Called before any subsequent job can reuse this key on the serial worker.
    fun endDecode(success: Boolean, directory: SceneDirectory?) {
        retire()
        if (!success) {
            ram?.close()
            discardOutlines()
            if (ram == null) directory?.discardIncomplete()
        } else if (ram == null && directory != null) {
            // The isolated service can send success before its finally block.
            File(target.path + ".raw").delete()
            File(target.path + ".phase").delete()
        }
    }

    fun commitOutlines(): Boolean = outlines?.commit() ?: false
    fun discardOutlines() { outlines?.discard() }

    private fun file(path: String, write: Boolean) = policy.resolve(path, write)

    @Synchronized override fun open(path: String, flags: Int): ParcelFileDescriptor {
        check(!retired) { "Decoder job ended" }
        val access = flags and OsConstants.O_ACCMODE
        val writing =
            access != OsConstants.O_RDONLY ||
                flags and (OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_APPEND) != 0
        if (path == outlineInput) {
            require(!writing)
            val file = outlines?.readable() ?: throw java.io.FileNotFoundException()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        if (path == outlineOutput) {
            require(access == OsConstants.O_WRONLY || access == OsConstants.O_RDWR)
            val pending = requireNotNull(outlines).beginWrite()
            return ParcelFileDescriptor.open(pending, ParcelFileDescriptor.MODE_WRITE_ONLY)
        }
        val resolved = file(path, writing)
        if (ram != null) return ram.open(resolved, flags)
        var mode =
            when (access) {
                OsConstants.O_WRONLY -> ParcelFileDescriptor.MODE_WRITE_ONLY
                OsConstants.O_RDWR -> ParcelFileDescriptor.MODE_READ_WRITE
                else -> ParcelFileDescriptor.MODE_READ_ONLY
            }
        if (flags and OsConstants.O_CREAT != 0) mode = mode or ParcelFileDescriptor.MODE_CREATE
        if (flags and OsConstants.O_TRUNC != 0) mode = mode or ParcelFileDescriptor.MODE_TRUNCATE
        if (flags and OsConstants.O_APPEND != 0) mode = mode or ParcelFileDescriptor.MODE_APPEND
        return disk { ParcelFileDescriptor.open(resolved, mode) }
    }

    @Synchronized override fun temporary(): ParcelFileDescriptor {
        check(!retired) { "Decoder job ended" }
        if (ram != null) return ram.temporary()
        val temporary = disk { File.createTempFile(target.name + "-spill-", ".tmp", target.parentFile) }
        try {
            return disk { ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_WRITE) }
        } finally {
            // The descriptor keeps storage alive until the decoder closes it or dies.
            temporary.delete()
        }
    }

    @Synchronized override fun size(path: String): Long {
        check(!retired) { "Decoder job ended" }
        return when (path) {
            outlineInput -> outlines?.readable()?.length() ?: -1L
            outlineOutput -> -1L
            else -> file(path, false).let { ram?.size(it) ?: if (it.isFile) it.length() else -1 }
        }
    }

    @Synchronized override fun alter(source: String, destination: String?): Int {
        check(!retired) { "Decoder job ended" }
        val original = file(source, true)
        if (ram != null) return ram.alter(original, destination?.let { file(it, true) })
        return if (destination == null) {
            if (original.delete() || !original.exists()) 0 else -OsConstants.EIO
        } else try {
            disk { android.system.Os.rename(original.path, file(destination, true).path) }
            0
        } catch (error: android.system.ErrnoException) {
            -error.errno
        }
    }

    override fun memory(): LongArray {
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return longArrayOf(
            info.totalMem,
            info.availMem,
            info.threshold,
            if (manager.isLowRamDevice) 1 else 0,
            if (info.lowMemory) 1 else 0,
            ram?.usedBytes() ?: 0L,
        )
    }
}

/** Used only in the isolated decoder. Native file bytes travel by FD, not Binder copies. */
internal object DecodeFiles {
    lateinit var broker: IDecodeFiles

    @JvmStatic
    fun open(path: String, flags: Int): Int =
        try {
            broker.open(path, flags).detachFd()
        } catch (error: Exception) {
            -OsConstants.EACCES
        }

    @JvmStatic
    fun temporary(): Int =
        try {
            broker.temporary().detachFd()
        } catch (error: Exception) {
            if (error.isStorageFull()) -OsConstants.ENOSPC else -OsConstants.EIO
        }

    @JvmStatic
    fun alter(source: String, destination: String?): Int =
        try {
            broker.alter(source, destination)
        } catch (error: Exception) {
            -OsConstants.EACCES
        }

    fun readText(path: String, limit: Long): String {
        val size = broker.size(path)
        require(size in 0..limit) { "Decoder metadata size invalid" }
        return ParcelFileDescriptor.AutoCloseInputStream(broker.open(path, OsConstants.O_RDONLY))
            .use { source ->
                val bytes = java.io.ByteArrayOutputStream()
                AttachmentCopy.copy(source, bytes, limit)
                bytes.toString(Charsets.UTF_8.name())
            }
    }
}
