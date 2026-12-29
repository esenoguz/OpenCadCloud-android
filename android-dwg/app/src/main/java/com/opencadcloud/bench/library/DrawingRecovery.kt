package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Only a completed provider backup or writer-verified output is eligible for recovery. */
internal data class DrawingRecovery(
    val file: File,
    val target: String,
    val digest: String,
    val original: Boolean,
    private val indexedName: String? = null,
) {
    private val folder get() = requireNotNull(file.parentFile)

    fun verify(): String {
        require(file.isFile && file.length() >= 6)
        val header = file.inputStream().use { stream ->
            String(ByteArray(6).also { check(stream.read(it) == 6) }, Charsets.US_ASCII)
        }
        require(header.startsWith("AC10") || header.startsWith("AC1."))
        val actual = CadTextGlyphs.sha256(file)
        check(digest == actual)
        return actual
    }

    fun recover(context: Context) {
        val sync = DrawingSync(context)
        val uri = Uri.parse(target)
        check(sync.canAccessOriginal(uri))
        restoreCopy(sync.recoveryStore(uri), context.noBackupFilesDir, context) { sync.canAccessOriginal(uri) }
    }

    // A verified indexed job can die between publishing its library entry
    // and removing its receipt. Only follow this job's exact destination.
    internal fun publishedCopy(store: LocalDrawings, canRestoreFonts: Boolean = false): File? {
        val name = indexedName ?: return null
        if (original || name.withoutCopyId() == name || !name.startsWith(folder.name + "-") ||
            !name.endsWith(".dwg") || name != File(name).name || '\\' in name ||
            File(folder, "restoring").exists()) return null
        val local = runCatching { store.recoveryTarget(name, digest) }.getOrNull() ?: return null
        return local.takeIf {
            it.isFile && it.length() == file.length() && CadTextGlyphs.sha256(it) == digest &&
                (store.sameFonts(file, it) || (canRestoreFonts && !CadTextGlyphs.sidecar(it).exists()))
        }
    }

    // A second prompt or an interrupted final marker must not publish a second
    // copy. Never match by content alone, as equal files may be unrelated.
    internal fun restoreCopy(store: LocalDrawings, tempDir: File, context: Context, allowed: () -> Boolean) = synchronized(restoreLock) {
        check(allowed() && candidate(folder, original) == this)
        val hash = verify()
        val pending = AtomicFile(File(folder, "restoring"))
        val prefix = (if (original) "Original-" else "Recovered-") + folder.name.take(8)
        val prior = pending.baseFile.takeIf { it.isFile && it.length() == 16L }?.readText()
            ?.takeIf { it.matches(Regex("[0-9a-f]{16}")) }
            ?.let { store.recoveryTarget("$prefix-$it.dwg", hash) }
        val fonts = CadTextGlyphs.sidecar(file).takeIf { CadTextGlyphs.matches(it, hash) }
        val local = publishedCopy(store, fonts != null) ?: prior?.takeIf {
            it.isFile && it.length() == file.length() && CadTextGlyphs.sha256(it) == hash &&
                (!CadTextGlyphs.sidecar(it).exists() || (fonts != null && store.sameFonts(file, it)))
        } ?: run {
            // Only link a disposable copy. The backup must remain independent.
            val temp = File.createTempFile("recovery-", ".part", tempDir)
            try {
                file.inputStream().use { input ->
                    FileOutputStream(temp).use { output ->
                        copyDrawing(input, output, file.length(), temp)
                        output.fd.sync()
                    }
                }
                check(CadTextGlyphs.sha256(temp) == hash && allowed())
                val name = recoveryDrawingName("$prefix.dwg")
                val token = name.removeSuffix(".dwg").takeLast(16)
                val destination = store.recoveryTarget(name, hash)
                check(!destination.exists() && !CadTextGlyphs.sidecar(destination).exists())
                pending.commitContents { it.write(token.toByteArray()) }
                check(pending.baseFile.readText() == token)
                val saved = store.saveVerified(name, temp, hash, reuse = false).drawing.file
                check(saved == destination && CadTextGlyphs.sha256(saved) == hash)
                saved
            } finally {
                temp.delete()
            }
        }
        check(allowed())
        if (fonts != null) {
            if (!CadTextGlyphs.sidecar(local).exists()) CadTextGlyphs.copySidecar(file, local)
            check(store.sameFonts(file, local))
        }
        check(allowed())
        finishRecovery(context)
        pending.delete()
    }

    private fun finishRecovery(context: Context) {
        if (!original && indexedName != null) {
            DraftJournal.acknowledgePublished(context, Uri.parse(target), digest, folder.name)
        }
        markRecovered()
    }

    fun markRecovered() {
        val marker = AtomicFile(File(folder, "recovered"))
        marker.commitContents { it.write(digest.toByteArray()) }
        check(marker.baseFile.readText() == digest)
    }

    companion object {
        private val restoreLock = Any()
        private val active = ConcurrentHashMap.newKeySet<File>()
        val changes = MutableStateFlow(0L)

        /** Persist the marker last so a partial copy can never become a recovery option. */
        fun prepare(file: File, target: Uri, digest: String, indexedName: String? = null) {
            val folder = requireNotNull(file.parentFile)
            active.add(folder)
            val data = JSONObject().put("target", target.toString()).put("sha256", digest)
                .apply { if (indexedName != null) put("indexedName", indexedName) }.toString()
            require(data.toByteArray().size <= 65536)
            val marker = AtomicFile(File(folder, "verified.json"))
            marker.commitContents { it.write(data.toByteArray()) }
            check(marker.baseFile.readText() == data)
        }

        fun finish(folder: File) {
            if (active.remove(folder) && folder.isDirectory) changes.value++
        }

        fun candidate(folder: File, original: Boolean): DrawingRecovery? {
            if (File(folder, "recovered").exists()) return null
            return receipt(folder, original)
        }

        // A retained save may still supply a retry after its recent copy has been refreshed.
        fun receipt(folder: File, original: Boolean): DrawingRecovery? {
            if (folder in active) return null
            val file = File(folder, if (original) "original.dwg" else "output.dwg")
            if (!file.isFile || file.length() < 6) return null
            val manifest = File(folder, "verified.json")
            if (!manifest.isFile || manifest.length() !in 1..65536) return null
            val data = runCatching { JSONObject(manifest.readText()) }.getOrNull() ?: return null
            val target = data.optString("target")
            val hash = data.optString("sha256")
            if (target.isBlank() || !hash.matches(Regex("[a-f0-9]{64}"))) return null
            return DrawingRecovery(file, target, hash, original, data.optString("indexedName").ifBlank { null })
        }

        fun available(context: Context): List<DrawingRecovery> {
            val sync = DrawingSync(context)
            fun scan(root: File, original: Boolean) = root.listFiles().orEmpty().mapNotNull { folder ->
                runCatching {
                    candidate(folder, original)?.takeIf { sync.canAccessOriginal(Uri.parse(it.target)) }
                }.getOrNull()
            }
            val originals = scan(File(context.filesDir, "markup-recovery"), true)
            val outputs = scan(File(context.noBackupFilesDir, "markup-jobs"), false).filterNot { item ->
                // A finished copy needs no second recovery prompt. An incomplete
                // publication remains recoverable, including a missing font file.
                item.indexedName != null && runCatching {
                    synchronized(restoreLock) {
                        val uri = Uri.parse(item.target)
                        if (item.publishedCopy(sync.recoveryStore(uri)) == null ||
                            !sync.canAccessOriginal(uri)) return@synchronized false
                        item.finishRecovery(context)
                        // Drop only the writer's disposable input, just as normal
                        // completion does. Keep the verified output and receipt.
                        File(item.folder, "input.dwg").delete()
                        true
                    }
                }.getOrDefault(false)
            }
            return (originals + outputs).sortedByDescending { it.file.lastModified() }
        }
    }
}
