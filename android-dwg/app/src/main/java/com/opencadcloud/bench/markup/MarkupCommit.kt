package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/**
 * Publishes only verified output. Provider writes keep a durable rollback copy until read-back
 * succeeds.
 */
internal class MarkupCommit(private val context: Context) {
    fun replace(uri: Uri, output: File, expectedSourceHash: String, outputHash: String) {
        if (uri.scheme == "file") {
            val target = File(requireNotNull(uri.path))
            if (
                target.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator) &&
                    target.parentFile?.name?.matches(Regex("[a-f0-9]{64}")) == true
            ) {
                File(target.path + ".edited").writeText("markup")
            }
            replaceFile(target, output, expectedSourceHash, outputHash)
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
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Orijinal dosya okunamıyor." }
                FileOutputStream(backup).use {
                    AttachmentCopy.copy(input, it, 128L * 1024 * 1024)
                    it.fd.sync()
                }
            }
            check(CadTextGlyphs.sha256(backup) == expectedSourceHash) {
                "Dosya başka bir uygulamada değişmiş. Yeniden açın."
            }
            DrawingRecovery.prepare(backup, uri, expectedSourceHash)
            // Probe write access without truncating the document first.
            context.contentResolver.openFileDescriptor(uri, "rw").use { requireNotNull(it) }
            writing = true
            write(uri, output)
            check(hash(uri) == outputHash) { "Dosyaya yazılan içerik doğrulanamadı." }
            recovery.deleteRecursively()
        } catch (error: Exception) {
            if (!writing) {
                recovery.deleteRecursively()
                throw error
            }
            val restored =
                runCatching {
                        write(uri, backup)
                        check(hash(uri) == expectedSourceHash)
                    }
                    .isSuccess
            if (restored) recovery.deleteRecursively()
            throw IllegalStateException(
                if (restored) "Kayıt tamamlanamadı; orijinal dosya geri yüklendi."
                else
                    "Dosya sağlayıcısı kaydı tamamlayamadı. Kurtarma kopyası uygulamada saklandı: ${recovery.name}",
                error,
            )
        } finally {
            DrawingRecovery.finish(recovery)
        }
    }

    private fun write(uri: Uri, file: File) {
        context.contentResolver.openOutputStream(uri, "rwt").use { output ->
            requireNotNull(output) { "Dosyaya yazılamıyor." }
            file.inputStream().use { it.copyTo(output, 1024 * 1024) }
            output.flush()
        }
    }

    private fun hash(uri: Uri): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        internal fun replaceFile(
            target: File,
            output: File,
            sourceHash: String,
            outputHash: String,
        ) {
            check(CadTextGlyphs.sha256(target) == sourceHash) { "Dosya değişmiş. Yeniden açın." }
            val stage = File.createTempFile(".markup-", ".part", target.parentFile)
            try {
                FileOutputStream(stage).use { dst ->
                    output.inputStream().use { it.copyTo(dst) }
                    dst.fd.sync()
                }
                check(CadTextGlyphs.sha256(stage) == outputHash) { "Yeni dosya doğrulanamadı." }
                check(CadTextGlyphs.sha256(target) == sourceHash) {
                    "Dosya kayıt sırasında değişmiş."
                }
                // Atomic rename also breaks hard links to immutable recent/cache snapshots.
                java.nio.file.Files.move(
                    stage.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                stage.delete()
            }
        }
    }
}
