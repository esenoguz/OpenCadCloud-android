package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Worker-only provider access, immutable staging and durable source binding. */
internal class DrawingOpenCoordinator(
    private val context: Context,
    private val recentDrawings: RecentDrawings,
    private val localDrawings: LocalDrawings,
) {
    private val contentResolver = context.contentResolver
    private val drawingOrigins = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
    data class Source(val name: String, val sizeHint: Long, val origin: String, val aliases: List<File>)
    data class Staged(val hash: String, val key: String, val bytes: Long)

    fun describe(uri: Uri, sourceName: String?, ramRetry: Boolean): Source {
        val localFile = if (uri.scheme == "file") File(uri.path!!) else null
        // Read both columns in one provider round trip. Keep single-column
        // fallback for providers which reject a combined projection.
        val metadata = if (localFile != null || sourceName != null) null else runCatching {
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val displayName = cursor.getString(cursor.getColumnIndexOrThrow(columns[0]))
                val length = cursor.getColumnIndex(columns[1])
                displayName to if (length >= 0 && !cursor.isNull(length)) cursor.getLong(length) else null
            }
        }.getOrNull()
        val name = sourceName ?: localFile?.name ?: metadata?.first
            ?: contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: "drawing.dwg"
        if (!name.endsWith(".dwg", true)) error("Yalnızca DWG dosyaları açılabilir")
        val sizeHint = localFile?.length() ?: metadata?.second ?: runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        }.getOrNull() ?: 0L
        val priorOrigin = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
        val aliases = if (ramRetry) emptyList() else
            drawingOrigins.all
                .filterValues { it == priorOrigin }
                .keys
                .mapNotNull {
                    Uri.parse(it).takeIf { u -> u.scheme == "file" }?.path?.let(::File)
                }
        val originalFile =
            Uri.parse(priorOrigin).takeIf { it.scheme == "file" }?.path?.let(::File)
        return Source(name, sizeHint, priorOrigin, aliases + listOfNotNull(originalFile))
    }

    fun stage(
        uri: Uri, fallback: File?, input: File, sizeHint: Long, ram: RamScene?,
        ramSource: SceneInput?, active: () -> Boolean,
    ): Staged {
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val stream = try {
            contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
        } catch (e: Exception) {
            if (fallback?.isFile != true) throw e
            fallback.inputStream()
        }
        stream.use { src ->
            (ram?.output(input) ?: input.outputStream()).use { dst ->
                val buf = ByteArray(if (sizeHint in 1..65536L) 65536 else 256 * 1024)
                while (true) {
                    if (!active()) throw java.util.concurrent.CancellationException()
                    val n = src.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > 128L * 1024 * 1024)
                        error("DWG boyutu 128 MB sınırını aşıyor.")
                    hash.update(buf, 0, n)
                    dst.write(buf, 0, n)
                }
            }
        }
        if (!active()) throw java.util.concurrent.CancellationException()
        ram?.seal(input)
        val signature =
            (ram?.input(input) ?: input.inputStream()).use {
                val bytes = ByteArray(6)
                java.io.DataInputStream(it).readFully(bytes)
                String(bytes, Charsets.US_ASCII)
            }
        if (!signature.startsWith("AC10") && !signature.startsWith("AC1."))
            error("Geçerli DWG imzası bulunamadı")
        val originalHash = hash.digest().digestHex()
        val fontData = if (ram == null) {
            if (uri.scheme == "file") CadTextGlyphs.copySidecar(File(uri.path!!), input)
            CadTextGlyphs.sidecar(input).let {
                if (it.isFile && CadTextGlyphs.matches(it, originalHash)) it
                else { it.delete(); null }
            }
        } else if (uri.scheme == "file") {
            val sidecar = CadTextGlyphs.sidecar(File(uri.path!!))
            if (sidecar.isFile && sidecar.length() <= CadTextGlyphs.MAX_BYTES &&
                CadTextGlyphs.matches(sidecar, originalHash)) {
                CadTextGlyphs.sidecar(input).also { dst ->
                    sidecar.inputStream().use { src ->
                        ram.output(dst).use { AttachmentCopy.copy(src, it, CadTextGlyphs.MAX_BYTES.toLong()) }
                    }
                    ram.seal(dst)
                    require(JSONObject(String(ramSource!!.bytes(dst), Charsets.UTF_8))
                        .getString("sourceSha256") == originalHash)
                }
            } else null
        } else null
        hash.update(originalHash.toByteArray())
        fontData?.let { ram?.input(it) ?: it.inputStream() }?.use { src ->
            val buf = ByteArray(65536)
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        val key = hash.digest().digestHex()
        return Staged(originalHash, key, size)
    }

    fun rememberSource(uri: Uri, source: Source, input: File, staged: Staged): Pair<File, Uri> {
        val (name, _, priorOrigin, aliases) = source
        val originalHash = staged.hash
        val durable =
            recentDrawings.rememberVersion(
                name,
                input,
                originalHash,
                aliases,
                uri.path?.takeIf { uri.scheme == "file" }?.let(::File),
            )
        val sourceUri = Uri.parse(priorOrigin)
        // Messaging attachments are read-only grants, not writable documents.
        // Import once; aliases subsequently reopen the edited local original.
        val imported =
            if (
                sourceUri.scheme == "content" &&
                    (sourceUri.authority == "com.whatsapp.provider.media" ||
                        sourceUri.authority == "com.whatsapp.w4b.provider.media")
            )
                localDrawings.save(name, reuse = false) { input.inputStream() }.drawing
            else null
        val saveTarget =
            imported?.let { Uri.fromFile(it.file) }
                ?: DrawingSaveOrigin.target(uri, priorOrigin, durable.file, context.cacheDir)
        imported?.let { CadTextGlyphs.copySidecar(input, it.file) }
        val recentUri = Uri.fromFile(durable.file).toString()
        drawingOrigins
            .edit()
            .putString(recentUri, saveTarget.toString())
            .putString(uri.toString(), saveTarget.toString())
            .putString(priorOrigin, saveTarget.toString())
            .commit().also { check(it) { "Kayıt konumu hatırlanamadı." } }
        return durable.file to saveTarget
    }
}
