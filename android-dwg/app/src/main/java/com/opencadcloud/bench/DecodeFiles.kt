package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File

/** Main-process capabilities: one input and this job's scene files, never account data. */
internal class DecodeFileBroker(context: Context, input: File, output: File) : IDecodeFiles.Stub() {
    private val policy = DecodeFilePolicy(input, output)
    private val target = policy.target
    private val manager = context.getSystemService(ActivityManager::class.java)

    private fun file(path: String, write: Boolean) = policy.resolve(path, write)

    override fun open(path: String, flags: Int): ParcelFileDescriptor {
        val access = flags and OsConstants.O_ACCMODE
        val writing =
            access != OsConstants.O_RDONLY ||
                flags and (OsConstants.O_CREAT or OsConstants.O_TRUNC) != 0
        val resolved = file(path, writing)
        var mode =
            when (access) {
                OsConstants.O_WRONLY -> ParcelFileDescriptor.MODE_WRITE_ONLY
                OsConstants.O_RDWR -> ParcelFileDescriptor.MODE_READ_WRITE
                else -> ParcelFileDescriptor.MODE_READ_ONLY
            }
        if (flags and OsConstants.O_CREAT != 0) mode = mode or ParcelFileDescriptor.MODE_CREATE
        if (flags and OsConstants.O_TRUNC != 0) mode = mode or ParcelFileDescriptor.MODE_TRUNCATE
        if (flags and OsConstants.O_APPEND != 0) mode = mode or ParcelFileDescriptor.MODE_APPEND
        return ParcelFileDescriptor.open(resolved, mode)
    }

    override fun temporary(): ParcelFileDescriptor {
        val temporary = File.createTempFile(target.name + "-spill-", ".tmp", target.parentFile)
        try {
            return ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_WRITE)
        } finally {
            // The descriptor keeps storage alive until the decoder closes it or dies.
            temporary.delete()
        }
    }

    override fun size(path: String): Long =
        file(path, false).let { if (it.isFile) it.length() else -1 }

    override fun alter(source: String, destination: String?): Int {
        val original = file(source, true)
        return if (destination == null) {
            if (original.delete() || !original.exists()) 0 else -OsConstants.EIO
        } else if (original.renameTo(file(destination, true))) 0 else -OsConstants.EIO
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
            -OsConstants.ENOSPC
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
