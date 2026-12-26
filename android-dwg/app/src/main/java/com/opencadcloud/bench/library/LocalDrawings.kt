package com.opencadcloud.bench

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class LocalDrawing(val file: File, val name: String, val bytes: Long)

class LocalDrawings(private val root: File) {
    data class Saved(val drawing: LocalDrawing, val added: Boolean)

    // DocumentsProvider allows external writes without updating our bookkeeping.
    // The directory name identifies the initial import, never the current bytes.
    private fun matchingCopy(directory: File, digest: String): File? =
        directory.listFiles()?.firstOrNull { file ->
            file.isFile && file.extension.equals("dwg", true) &&
                CadTextGlyphs.sha256(file) == digest
        }

    /** The caller has already copied and hashed this immutable private DWG. */
    @Synchronized
    fun saveVerified(name: String, source: File, sha256: String, reuse: Boolean = true): Saved {
        require(sha256.matches(Regex("[a-f0-9]{64}")) && source.isFile)
        root.mkdirs()
        val dir = File(root, sha256)
        if (reuse) matchingCopy(dir, sha256)
            ?.let {
                return Saved(LocalDrawing(it, it.name, it.length()), false)
            }
        val safe =
            name
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_")
                .take(160)
                .replace(Regex("(?i)\\.dwg$"), "")
                .ifBlank { "Çizim" } + ".dwg"
        check(dir.isDirectory || dir.mkdir()) { "Kayıt klasörü oluşturulamadı." }
        val target =
            File(dir, safe).let {
                if (it.exists()) File(dir, "${java.util.UUID.randomUUID()}-$safe") else it
            }
        // An independent directory entry survives cache eviction; no second 50 MB
        // hash/copy is needed on the same private filesystem. Other filesystems copy.
        try {
            android.system.Os.link(source.path, target.path)
        } catch (e: android.system.ErrnoException) {
            val temp = File.createTempFile("copy-", ".part", dir)
            try {
                source.inputStream().use { input ->
                    temp.outputStream().use { input.copyTo(it, 1024 * 1024) }
                }
                check(temp.renameTo(target)) { "Dosya kaydedilemedi." }
            } finally {
                temp.delete()
            }
        }
        return Saved(LocalDrawing(target, target.name, target.length()), true)
    }

    fun list(): List<LocalDrawing> =
        root
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.matches(Regex("[a-f0-9]{64}")) }
            .flatMap { dir ->
                dir.listFiles()
                    .orEmpty()
                    .filter { it.isFile && it.name.endsWith(".dwg", true) }
                    .map { LocalDrawing(it, it.name, it.length()) }
            }
            .sortedBy { it.name.lowercase() }

    @Synchronized
    fun save(name: String, reuse: Boolean = true, source: () -> InputStream): Saved {
        root.mkdirs()
        val temp = File.createTempFile("copy-", ".part", root)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var size = 0L
            source().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        require(size <= 128L * 1024 * 1024) { "DWG boyutu 128 MB sınırını aşıyor." }
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            val signature =
                temp.inputStream().use {
                    val b = ByteArray(6)
                    require(it.read(b) == 6) { "Geçersiz DWG" }
                    String(b, Charsets.US_ASCII)
                }
            require(signature.startsWith("AC10") || signature.startsWith("AC1.")) { "Geçersiz DWG" }
            val key = hash.digest().digestHex()
            val dir = File(root, key)
            if (reuse) matchingCopy(dir, key)
                ?.let {
                    return Saved(LocalDrawing(it, it.name, it.length()), false)
                }
            val safe =
                name
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                    .replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_")
                    .take(160)
                    .replace(Regex("(?i)\\.dwg$"), "")
                    .ifBlank { "Çizim" } + ".dwg"
            check(dir.isDirectory || dir.mkdir()) { "Kayıt klasörü oluşturulamadı." }
            val target =
                File(dir, safe).let {
                    if (it.exists()) File(dir, "${java.util.UUID.randomUUID()}-$safe") else it
                }
            check(temp.renameTo(target)) { "Dosya kaydedilemedi. Boş alanı kontrol edin." }
            return Saved(LocalDrawing(target, target.name, size), true)
        } finally {
            temp.delete()
        }
    }
}
