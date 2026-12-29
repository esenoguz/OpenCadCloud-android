package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class LocalDrawing(val file: File, val name: String, val bytes: Long)

// Keep room for recovery receipts and temporary metadata. Unknown-length provider
// streams may never exceed the initial budget, even if disk space later increases.
private const val COPY_RESERVE = 16L * 1024 * 1024
private const val SPACE_CHECK_INTERVAL = 4L * 1024 * 1024

internal fun copyDrawing(
    input: InputStream, output: java.io.OutputStream, expectedBytes: Long?,
    target: File? = null, progress: (Long) -> Unit = {},
): Long {
    require(expectedBytes == null || expectedBytes > 0) { "Geçersiz DWG" }
    val available = target?.let { it.usableSpace - COPY_RESERVE } ?: requireNotNull(expectedBytes)
    val spaceError = "Cihazda yeterli boş alan yok."
    check(available >= (expectedBytes ?: 1L)) { spaceError }
    val buffer = ByteArray(65536)
    var size = 0L
    var sinceCheck = 0L
    var remaining = available
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        check(n > 0 && (expectedBytes == null || n <= expectedBytes - size)) { "Dosya değişmiş. Yeniden açın." }
        if (target != null && sinceCheck >= SPACE_CHECK_INTERVAL) {
            remaining = minOf(remaining, target.usableSpace - COPY_RESERVE)
            sinceCheck = 0L
        }
        check(n <= remaining) { spaceError }
        output.write(buffer, 0, n)
        size += n
        sinceCheck += n
        remaining -= n
        progress(size)
    }
    check(size > 0 && (expectedBytes == null || size == expectedBytes)) { "Dosya değişmiş. Yeniden açın." }
    return size
}

internal fun copyProviderDrawing(context: Context, uri: Uri, target: File): Long {
    val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
    return requireNotNull(descriptor) { "Orijinal dosya okunamıyor." }.use { asset ->
        val length = asset.length.takeIf { it >= 0 }
        asset.createInputStream().use { input ->
            target.outputStream().use { output ->
                val copied = copyDrawing(input, output, length, target)
                output.fd.sync()
                copied
            }
        }
    }
}

// Stage on the destination filesystem. Only a bounded, synced and verified copy
// may reach either the create-only or atomic replacement step.
internal inline fun withVerifiedDrawingCopy(
    source: File, target: File, expected: String, failure: String, publish: (File) -> Unit,
) {
    val length = source.length()
    require(length > 0) { failure }
    val temp = File.createTempFile(".markup-", ".part", requireNotNull(target.parentFile))
    try {
        source.inputStream().use { input ->
            temp.outputStream().use { output ->
                copyDrawing(input, output, length, temp)
                output.fd.sync()
            }
        }
        check(CadTextGlyphs.sha256(temp) == expected) { failure }
        publish(temp)
    } finally {
        temp.delete()
    }
}

internal fun publishDrawingCopy(source: File, target: File, expected: String) {
    withVerifiedDrawingCopy(source, target, expected, "Yerel kayıt doğrulanamadı.") { temp ->
        java.nio.file.Files.move(temp.toPath(), target.toPath())
    }
}

/** Only pass bytes belonging to the displayed frame to the editor or writer. */
internal fun stageBoundDrawing(source: File, target: File, binding: DraftBinding): String {
    check(target.createNewFile()) { "Geçici klasör oluşturulamadı." }
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = source.inputStream().use { input ->
            java.security.DigestOutputStream(target.outputStream(), digest).use { output ->
                copyDrawing(input, output, source.length(), target)
            }
        }
        val hash = digest.digest().digestHex()
        check(size > 0 && hash == binding.revision) { "Dosya değişmiş. Yeniden açın." }
        return hash
    } catch (failure: Throwable) {
        target.delete()
        throw failure
    }
}

// A deleted URI may still own a queued upload, annotations or a draft journal.
// Repeated recovery of identical bytes must never revive that identity.
internal fun recoveryDrawingName(name: String): String {
    val stem = name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("(?i)\\.dwg$"), "").ifBlank { "Çizim" }
    val suffix = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
    return boundedStem(stem, 134, 190) + "-" + suffix + ".dwg"
}

private fun boundedStem(stem: String, units: Int, maxBytes: Int): String {
    val short = StringBuilder()
    var bytes = 0
    for (point in stem.codePoints().iterator()) {
        bytes += when {
            point < 128 -> 1
            point < 2048 -> 2
            point < 65536 -> 3
            else -> 4
        }
        if (bytes > maxBytes || short.length + Character.charCount(point) > units) break
        short.appendCodePoint(point)
    }
    return short.toString()
}

private fun drawingStem(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_")
        .replace(Regex("(?i)\\.dwg$"), "").ifBlank { "Çizim" }

internal fun drawingShareLabel(name: String) = boundedStem(drawingStem(name), 160, 230) + ".dwg"

// Keep independent edits distinct even after a deleted URI is reused. The library
// already formats this private prefix as a local timestamp in the file list.
internal fun localDrawingTarget(dir: File, name: String, independent: Boolean = false): File {
    val stem = drawingStem(name)
    if (!independent) {
        val file = File(dir, boundedStem(stem, 160, 230) + ".dwg")
        if (!file.exists() && !CadTextGlyphs.sidecar(file).exists()) return file
    }
    return File(dir, independentDrawingName(name, java.util.UUID.randomUUID().toString()))
}

internal fun independentDrawingName(name: String, job: String): String {
    val base = boundedStem(drawingStem(name).withoutCopyId().ifBlank { "Çizim" }, 119, 190)
    return "$job-$base.dwg"
}

/** Match the staged DWG and the exact font sidecar used to build the RAM scene. */
internal class RamSaveGuard(private val sourceKey: String, private val session: MarkupSession,
                            private val checkAccess: () -> Unit) {
    fun matches(file: File, revision: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(revision.toByteArray())
        val metadata = CadTextGlyphs.sidecar(file)
        if (metadata.exists()) {
            if (!metadata.isFile || metadata.length() > CadTextGlyphs.MAX_BYTES) return false
            metadata.inputStream().use { input ->
                val buf = ByteArray(65536)
                var size = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > CadTextGlyphs.MAX_BYTES) return false
                    digest.update(buf, 0, n)
                }
            }
        }
        return digest.digest().digestHex() == sourceKey
    }

    fun publish(action: () -> Unit) {
        checkAccess()
        session.publish(action)
    }
}

class LocalDrawings(private val root: File) {
    data class Saved(val drawing: LocalDrawing, val added: Boolean)

    // DocumentsProvider allows external writes without updating our bookkeeping.
    // The directory name identifies the initial import, never the current bytes.
    private fun matchingCopy(directory: File, digest: String, displayed: File? = null, guard: RamSaveGuard? = null): File? =
        directory.listFiles()?.firstOrNull { file ->
            file.isFile && file.extension.equals("dwg", true) &&
                file.length() > 0 && CadTextGlyphs.sha256(file) == digest &&
                (displayed == null || sameFonts(displayed, file)) && guard?.matches(file, digest) != false
        }

    // The recovery job supplies a fresh random basename, never a stored path.
    internal fun recoveryTarget(name: String, digest: String): File {
        require(digest.matches(Regex("[a-f0-9]{64}")) && name == File(name).name)
        val directory = File(root, digest)
        val file = File(directory, name)
        check(directory.canonicalFile.parentFile == root.canonicalFile &&
            file.canonicalFile == File(directory.canonicalFile, name))
        return file
    }

    // A writable provider entry must never share an inode with a live recovery job.
    // The exact indexed name lets a restarted job find its own publication.
    @Synchronized
    internal fun saveRecovery(name: String, source: File, sha256: String, indexedName: String? = null): File {
        val filename = indexedName ?: recoveryDrawingName(drawingStem(name))
        val target = recoveryTarget(filename, sha256)
        val dir = requireNotNull(target.parentFile)
        check(dir.isDirectory || dir.mkdirs()) { "Kayıt klasörü oluşturulamadı." }
        check(!target.exists() && !CadTextGlyphs.sidecar(target).exists()) { "Yeni kopya oluşturulamadı." }
        publishDrawingCopy(source, target, sha256)
        return target
    }

    /** The caller has already copied and hashed this immutable private DWG. */
    @Synchronized
    fun saveVerified(
        name: String, source: File, sha256: String, reuse: Boolean = true,
    ): Saved {
        require(sha256.matches(Regex("[a-f0-9]{64}")) && source.isFile)
        root.mkdirs()
        val dir = File(root, sha256)
        if (reuse) matchingCopy(dir, sha256)
            ?.let {
                return Saved(LocalDrawing(it, it.name, it.length()), false)
            }
        check(dir.isDirectory || dir.mkdir()) { "Kayıt klasörü oluşturulamadı." }
        val target = localDrawingTarget(dir, name)
        // An independent directory entry survives cache eviction; no second 50 MB
        // hash/copy is needed on the same private filesystem. Other filesystems copy.
        try {
            android.system.Os.link(source.path, target.path)
        } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.EEXIST) throw e
            publishDrawingCopy(source, target, sha256)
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

    internal fun sameFonts(source: File, target: File): Boolean {
        val a = CadTextGlyphs.sidecar(source)
        val b = CadTextGlyphs.sidecar(target)
        if (!a.exists() && !b.exists()) return true
        return a.isFile && b.isFile && a.length() == b.length() &&
            a.length() <= CadTextGlyphs.MAX_BYTES && CadTextGlyphs.sha256(a) == CadTextGlyphs.sha256(b)
    }

    // A local plan's directory identifies the document, not its latest content.
    @Synchronized
    internal fun saveDisplayed(name: String, source: File, binding: DraftBinding,
                               guard: RamSaveGuard? = null, providerFile: File? = null): Saved {
        return existingDrawing(binding, source, guard, providerFile)
            ?: saveCopy(name, true, source, binding.revision, guard) { source.inputStream() }
    }

    private fun existingDrawing(binding: DraftBinding, source: File, guard: RamSaveGuard?, providerFile: File?): Saved? {
        val uri = android.net.Uri.parse(binding.uri)
        val local = providerFile ?: uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
        if (local != null && local.isFile &&
            local.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            check(local.length() > 0 && CadTextGlyphs.sha256(local) == binding.revision) {
                "Dosya değişmiş. Yeniden açın."
            }
            if ((source == local || sameFonts(source, local)) && guard?.matches(local, binding.revision) != false) {
                guard?.publish { }
                return Saved(LocalDrawing(local, local.name, local.length()), false)
            }
        }
        return null
    }

    @Synchronized
    fun save(name: String, reuse: Boolean = true, source: () -> InputStream): Saved =
        saveCopy(name, reuse, null, null, source = source)

    // Validate the bytes actually copied. A pre-copy check alone races file replacement.
    @Synchronized
    internal fun shareCopy(name: String, source: File, revision: String): File =
        saveCopy(name, true, null, revision, expectedBytes = source.length()) { source.inputStream() }.drawing.file

    @Synchronized
    internal fun saveProvider(name: String, binding: DraftBinding, guard: RamSaveGuard,
                              source: () -> InputStream) =
        saveCopy(name, true, null, binding.revision, guard, source = source)

    private fun saveCopy(name: String, reuse: Boolean, displayed: File?, revision: String?,
                         guard: RamSaveGuard? = null,
                         expectedBytes: Long? = displayed?.length(),
                         source: () -> InputStream): Saved {
        root.mkdirs()
        val temp = File.createTempFile("copy-", ".part", root)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            val size = source().use { input ->
                java.security.DigestOutputStream(temp.outputStream(), hash).use { output ->
                    copyDrawing(input, output, expectedBytes, temp)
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
            check(revision == null || revision == key) { "Dosya değişmiş. Yeniden açın." }
            val dir = File(root, key)
            if (reuse) matchingCopy(dir, key, displayed, guard)
                ?.let {
                    guard?.publish { }
                    return Saved(LocalDrawing(it, it.name, it.length()), false)
                }
            check(dir.isDirectory || dir.mkdir()) { "Kayıt klasörü oluşturulamadı." }
            val target = localDrawingTarget(dir, name)
            // Publish metadata only for a fresh copy. Reuse must never change another drawing.
            val metadata = displayed?.let(CadTextGlyphs::sidecar)?.takeIf { it.isFile }
            val dest = CadTextGlyphs.sidecar(target)
            var createdMetadata = false
            try {
                if (metadata != null) {
                    check(dest.createNewFile())
                    createdMetadata = true
                    metadata.inputStream().use { input ->
                        dest.outputStream().use { output ->
                            AttachmentCopy.copy(input, output, CadTextGlyphs.MAX_BYTES.toLong())
                        }
                    }
                    check(CadTextGlyphs.matches(dest, key)) { "Dosya değişmiş. Yeniden açın." }
                }
                fun move() { java.nio.file.Files.move(temp.toPath(), target.toPath()) }
                if (guard == null) move() else {
                    check(guard.matches(target, key)) { "Dosya değişmiş. Yeniden açın." }
                    guard.publish(::move)
                }
            } catch (error: Exception) {
                if (createdMetadata) dest.delete()
                throw error
            }
            return Saved(LocalDrawing(target, target.name, size), true)
        } finally {
            temp.delete()
        }
    }
}
