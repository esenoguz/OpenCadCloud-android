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
    val digest: String?,
    val original: Boolean,
) {
    private val folder get() = requireNotNull(file.parentFile)

    fun verify(): String {
        require(file.length() in 6..128L * 1024 * 1024)
        val header = file.inputStream().use { stream ->
            String(ByteArray(6).also { check(stream.read(it) == 6) }, Charsets.US_ASCII)
        }
        // Older target.txt backups predate the digest manifest. They can only be copied out.
        require(header.startsWith("AC10") || header.startsWith("AC1."))
        val actual = CadTextGlyphs.sha256(file)
        check(digest == null || digest == actual)
        return actual
    }

    fun recover(context: Context) {
        val sync = DrawingSync(context)
        val uri = Uri.parse(target)
        check(sync.canAccessOriginal(uri))
        check(candidate(folder, original) == this)
        val hash = verify()
        // LocalDrawings may use a hard link. Only link a disposable copy, never the backup,
        // since another app can later modify a shared local drawing in place.
        val temp = File.createTempFile("recovery-", ".part", context.noBackupFilesDir)
        try {
            file.inputStream().use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(CadTextGlyphs.sha256(temp) == hash)
            check(sync.canAccessOriginal(uri))
            val name = (if (original) "Original-" else "Recovered-") + folder.name.take(8) + ".dwg"
            val local = sync.recoveryStore(uri)
                .saveVerified(name, temp, hash, reuse = false).drawing.file
            check(CadTextGlyphs.sha256(local) == hash)
            if (CadTextGlyphs.matches(CadTextGlyphs.sidecar(file), hash)) {
                CadTextGlyphs.copySidecar(file, local)
            }
            AtomicFile(File(folder, "recovered")).commitContents { it.write(hash.toByteArray()) }
        } finally {
            temp.delete()
        }
    }

    companion object {
        private val active = ConcurrentHashMap.newKeySet<File>()
        val changes = MutableStateFlow(0L)

        /** Persist the marker last so a partial copy can never become a recovery option. */
        fun prepare(file: File, target: Uri, digest: String) {
            val folder = requireNotNull(file.parentFile)
            active.add(folder)
            val data = JSONObject().put("target", target.toString()).put("sha256", digest).toString()
            require(data.toByteArray().size <= 65536)
            val marker = AtomicFile(File(folder, "verified.json"))
            marker.commitContents { it.write(data.toByteArray()) }
            check(marker.baseFile.readText() == data)
        }

        fun finish(folder: File) {
            if (active.remove(folder) && folder.isDirectory) changes.value++
        }

        fun candidate(folder: File, original: Boolean): DrawingRecovery? {
            if (folder in active || File(folder, "recovered").exists()) return null
            val file = File(folder, if (original) "original.dwg" else "output.dwg")
            if (!file.isFile || file.length() !in 6..128L * 1024 * 1024) return null
            val manifest = File(folder, "verified.json")
            val legacy = File(folder, "target.txt")
            if (manifest.isFile && manifest.length() in 1..65536) {
                val data = runCatching { JSONObject(manifest.readText()) }.getOrNull() ?: return null
                val target = data.optString("target")
                val hash = data.optString("sha256")
                if (target.isBlank() || !hash.matches(Regex("[a-f0-9]{64}"))) return null
                return DrawingRecovery(file, target, hash, original)
            }
            if (original && !manifest.exists() && legacy.isFile && legacy.length() in 1..65536) {
                val target = legacy.readText()
                if (target.startsWith("content://")) return DrawingRecovery(file, target, null, true)
            }
            return null
        }

        fun available(context: Context): List<DrawingRecovery> {
            val sync = DrawingSync(context)
            fun scan(root: File, original: Boolean) = root.listFiles().orEmpty().mapNotNull { folder ->
                runCatching {
                    candidate(folder, original)?.takeIf { sync.canAccessOriginal(Uri.parse(it.target)) }
                }.getOrNull()
            }
            val originals = scan(File(context.filesDir, "markup-recovery"), true)
            val outputs = scan(File(context.noBackupFilesDir, "markup-jobs"), false)
            return (originals + outputs).sortedByDescending { it.file.lastModified() }
        }
    }
}
