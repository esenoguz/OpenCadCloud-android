package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.InputStream
import java.io.File

internal class DrawingRevisionConflict(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Publishes only verified output. Provider writes keep a durable rollback copy until read-back
 * succeeds.
 */
internal class MarkupCommit(
    private val context: Context,
    private val writeChunk: (FileDescriptor, ByteArray, Int, Int) -> Int = Os::write,
) {
    fun replaceLocal(target: File, output: File, expectedSourceHash: String, outputHash: String) {
        if (
            target.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator) &&
                target.parentFile?.name?.matches(Regex("[a-f0-9]{64}")) == true
        ) {
            File(target.path + ".edited").writeText("markup")
        }
        replaceFile(target, output, expectedSourceHash, outputHash)
    }

    fun replace(uri: Uri, output: File, expectedSourceHash: String, outputHash: String) {
        if (uri.scheme == "file") {
            val target = File(requireNotNull(uri.path))
            replaceLocal(target, output, expectedSourceHash, outputHash)
            return
        }
        require(uri.scheme == "content") {
            "Bu dosyaya yazılamıyor. Yazılabilir bir klasörden açın."
        }
        val recovery =
            File(context.filesDir, "markup-recovery/${java.util.UUID.randomUUID()}").apply {
                mkdirs()
            }
        val backup = File(recovery, "original.dwg")
        var writing = false
        try {
            copyProviderDrawing(context, uri, backup)
            if (CadTextGlyphs.sha256(backup) != expectedSourceHash) throw DrawingRevisionConflict("Dosya başka bir uygulamada değişmiş. Yeniden açın.")
            DrawingRecovery.prepare(backup, uri, expectedSourceHash)
            // Validate and write the same seekable handle. Reopening the URI in
            // truncating mode could otherwise erase a revision we never checked.
            val descriptor = try {
                checkNotNull(context.contentResolver.openFileDescriptor(uri, "rw"))
            } catch (error: Exception) {
                throw IllegalStateException("Kaynak konuma yazılamadı.", error)
            }
            val progress = WriteProgress()
            descriptor.use { handle ->
                val fd = handle.fileDescriptor
                if (!matches(handle, backup.length(), expectedSourceHash))
                    throw DrawingRevisionConflict("Dosya başka bir uygulamada değişmiş. Yeniden açın.")
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
                Os.ftruncate(fd, 0)
                writing = true
                try {
                    write(fd, output, progress)
                    check(progress.hash == outputHash) { "Yeni dosya doğrulanamadı." }
                } catch (error: Exception) {
                    // Only undo our own partial write, on this handle and while
                    // its complete contents still match the acknowledged prefix.
                    val restored = runCatching {
                        check(matches(handle, progress.size, progress.hash))
                        Os.lseek(fd, 0, OsConstants.SEEK_SET)
                        Os.ftruncate(fd, 0)
                        write(fd, backup, null)
                        check(matches(handle, backup.length(), expectedSourceHash))
                    }.isSuccess
                    if (restored) throw Restored(error)
                    throw error
                }
            }
            check(matches(uri, progress.size, outputHash)) { "Dosyaya yazılan içerik doğrulanamadı." }
            recovery.deleteRecursively()
        } catch (error: Exception) {
            if (!writing) {
                recovery.deleteRecursively()
                throw error
            }
            // After close the provider may already point to another document.
            // Never initiate a second write by URI, even on a read-back error.
            if (error is Restored && runCatching { matches(uri, backup.length(), expectedSourceHash) }.getOrDefault(false)) {
                recovery.deleteRecursively()
                throw IllegalStateException("Kayıt tamamlanamadı; orijinal dosya geri yüklendi.", error)
            }
            throw DrawingRevisionConflict(
                "Dosya sağlayıcısı kaydı tamamlayamadı. Kurtarma kopyası uygulamada saklandı: ${recovery.name}", error)
        } finally {
            DrawingRecovery.finish(recovery)
        }
    }

    private class Restored(cause: Exception) : Exception(cause)

    // The source path can change after a short write. Record only bytes
    // acknowledged by the descriptor and finalize the digest once writing stops.
    private class WriteProgress {
        private val digest = java.security.MessageDigest.getInstance("SHA-256")
        var size = 0L
            private set
        val hash by lazy(LazyThreadSafetyMode.NONE) { digest.digest().digestHex() }

        fun accepted(bytes: ByteArray, offset: Int, count: Int) {
            digest.update(bytes, offset, count)
            size += count
        }
    }

    private fun write(fd: FileDescriptor, file: File, progress: WriteProgress?) {
        val buffer = ByteArray(65536)
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                var offset = 0
                while (offset < count) {
                    val n = writeChunk(fd, buffer, offset, count - offset)
                    check(n in 1..(count - offset))
                    progress?.accepted(buffer, offset, n)
                    offset += n
                }
            }
        }
        Os.fsync(fd)
    }

    private fun matches(uri: Uri, size: Long, expected: String): Boolean =
        requireNotNull(context.contentResolver.openInputStream(uri)).use { matches(it, size, expected) }

    private fun matches(handle: ParcelFileDescriptor, size: Long, expected: String): Boolean {
        Os.lseek(handle.fileDescriptor, 0, OsConstants.SEEK_SET)
        return ParcelFileDescriptor.AutoCloseInputStream(handle.dup()).use { matches(it, size, expected) }
    }

    private fun matches(input: InputStream, size: Long, expected: String): Boolean =
        digest(input, size) == expected && input.read() == -1

    private fun digest(input: InputStream, size: Long): String? {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var remaining = size
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (n <= 0) return null
            digest.update(buffer, 0, n)
            remaining -= n
        }
        return digest.digest().digestHex()
    }

    companion object {
        internal fun replaceFile(
            target: File,
            output: File,
            sourceHash: String,
            outputHash: String,
        ) {
            if (CadTextGlyphs.sha256(target) != sourceHash) throw DrawingRevisionConflict("Dosya değişmiş. Yeniden açın.")
            withVerifiedDrawingCopy(output, target, outputHash, "Yeni dosya doğrulanamadı.") { stage ->
                if (CadTextGlyphs.sha256(target) != sourceHash) throw DrawingRevisionConflict("Dosya kayıt sırasında değişmiş.")
                // Atomic rename also breaks hard links to immutable recent/cache snapshots.
                java.nio.file.Files.move(
                    stage.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }
}
