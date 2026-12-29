package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

internal fun pre2000Drawing(signature: String) =
    signature == "AC1006" || signature == "AC1009" || signature == "AC1012" || signature == "AC1014"

// The isolated reader validates the container and the indexed sections.
internal fun tryExternalReader(signature: String, size: Long, header: ByteArray): Boolean {
    if (size < 21L) return false
    return when (signature) {
        "AC1006", "AC1009", "AC1021", "AC1024", "AC1027", "AC1032" -> true
        "AC1012", "AC1014", "AC1015", "AC1018" ->
            header.size >= 21 && header[20].toInt() == 0 &&
                when (header[19].toInt()) {
                    in 3..9, in 11..21, in 25..33, in 35..37, 39, 40, 42, 44 -> true
                    34 -> signature == "AC1015" // CP1255 is display-only.
                    else -> false
                }
        else -> false
    }
}

/** Worker-only provider access, immutable staging and durable source binding. */
internal class DrawingOpenCoordinator(
    private val context: Context,
    private val recentDrawings: RecentDrawings,
    private val localDrawings: LocalDrawings,
) {
    private val contentResolver = context.contentResolver
    private val drawingOrigins = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
    data class Source(val name: String, val sizeHint: Long, val origin: String, val aliases: List<File>)
    // A retry is read-only. It may use only the durable copy linked to this
    // destination and must reproduce the revision staged before the failure.
    data class RamRetry(val target: Uri, val name: String?, val hash: String? = null, val copy: File? = null,
                        val sourceKey: String? = null) {
        // A RAM scene may identify a record, but cannot supply a writable DWG.
        fun pinBinding(displayed: Uri?, frame: String): DraftBinding? {
            val digest = hash ?: return null
            if (target != displayed || target == Uri.EMPTY || frame.drawingFrame() == null ||
                digest.length != 64 || digest.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            return DraftBinding(target.toString(), digest, frame)
        }
    }

    // Never expose a decoder cache or a recovery job. A provider document
    // can have a durable destination only after an explicit My Files save.
    private fun localSource(retry: RamRetry, expected: DisplayedShare, saved: SavedRamShare?,
                            allowed: (Uri) -> Boolean): File {
        check(expected.current() && retry.pinBinding(Uri.parse(expected.binding.uri), expected.binding.frame) == expected.binding)
        val uri = if (saved == null) retryInput(retry, allowed) else {
            check(retry.copy == null && retry.target.scheme == "content" && saved.displayed == expected)
            check(allowed(retry.target) && allowed(saved.uri))
            saved.uri
        }
        check(uri.scheme == "file")
        val file = File(checkNotNull(uri.path))
        val path = file.canonicalPath
        check(file.isFile && listOf("drawings", "recent-drawings").any {
            path.startsWith(File(context.filesDir, it).canonicalPath + File.separator)
        })
        return file
    }

    fun durableFile(retry: RamRetry, expected: DisplayedShare, saved: SavedRamShare? = null,
                    allowed: (Uri) -> Boolean): File {
        val file = localSource(retry, expected, saved, allowed)
        val digest = MessageDigest.getInstance("SHA-256")
        val sink = object : java.io.OutputStream() {
            override fun write(b: Int) = digest.update(b.toByte())
            override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
        }
        file.inputStream().use { copyDrawing(it, sink, file.length()) }
        expected.verify(digest.digest().digestHex())
        return file
    }

    fun saveRam(name: String, retry: RamRetry, expected: DisplayedShare) =
        copyRam(name, retry, expected, share = false)

    fun shareRam(name: String, retry: RamRetry, expected: DisplayedShare, saved: SavedRamShare? = null): Uri {
        if (saved != null || retry.copy != null || retry.target.scheme != "content") {
            // shareCopy verifies the actual copied bytes, so do not read the whole file twice.
            val file = localSource(retry, expected, saved, DocumentAccess(context).snapshot())
            return context.createDrawingShareSnapshot(name, file, expected)
        }
        // Never grant the incoming URI. Its provider can replace the document after selection.
        val copy = copyRam(SHARE_FILE, retry, expected, share = true).drawing.file
        return context.drawingShareUri(copy, expected, name)
    }

    private fun copyRam(name: String, retry: RamRetry, expected: DisplayedShare, share: Boolean): LocalDrawings.Saved {
        val sessions = CloudSessionStore(context)
        val session = checkNotNull(sessions.markupSession(sessions.sessionRevision(), expected.generation)) {
            "Oturum değişti."
        }
        val binding = expected.binding
        check(retry.pinBinding(Uri.parse(binding.uri), binding.frame) == binding) { "Çizim değişti." }
        val access = DocumentAccess(context)
        val uri = retryInput(retry, access.snapshot())
        val file = if (uri.scheme == "content") null else durableFile(retry, expected, allowed = access.snapshot())
        val origin = drawingOrigins.getString(retry.target.toString(), null)?.let(Uri::parse) ?: retry.target
        val store = if (share) context.drawingShareStore()
            else DrawingSync(context).recoveryStore(origin)
        val guard = RamSaveGuard(checkNotNull(retry.sourceKey), session) {
            val allowed = access.snapshot()
            check(allowed(origin) && retryInput(retry, allowed) == uri &&
                (drawingOrigins.getString(retry.target.toString(), null)?.let(Uri::parse) ?: retry.target) == origin) {
                "Çizim değişti."
            }
        }
        // Match staging: our document provider may have version-bound font data.
        val backing = file ?: context.providerDrawingFile(uri)
        if (backing != null) {
            val local = if (share || file != null) null else context.libraryDrawing(uri)
            return store.saveDisplayed(name, backing, binding, guard, local)
        }
        return store.saveProvider(name, binding, guard) {
            contentResolver.openInputStream(uri) ?: error("Dosya kaydedilemedi.")
        }
    }

    fun retryInput(retry: RamRetry, allowed: (Uri) -> Boolean): Uri {
        check(allowed(retry.target)) { "Çizim değişti." }
        val file = retry.copy ?: return retry.target
        val alias = Uri.fromFile(file)
        check(retry.hash != null && file.isFile && allowed(alias) &&
            drawingOrigins.getString(alias.toString(), null) == retry.target.toString()) { "Çizim değişti." }
        return alias
    }

    data class Staged(val hash: String, val key: String, val bytes: Long, val fallbackFile: File?,
                      val tryExternalReader: Boolean)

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
        val aliases = if (ramRetry) emptyList() else {
            val destinations = context.recentOrigins(priorOrigin)
            drawingOrigins.all
                .filterValues { it is String && it in destinations }
                .keys
                .mapNotNull {
                    Uri.parse(it).takeIf { u -> u.scheme == "file" }?.path?.let(::File)
                }
        }
        val originalFile =
            Uri.parse(priorOrigin).takeIf { it.scheme == "file" }?.path?.let(::File)
        return Source(name, sizeHint, priorOrigin, aliases + listOfNotNull(originalFile))
    }

    // A private writer output cannot be opened through DocumentAccess. For an
    // unavailable provider, only the completed job for this exact save may
    // supply staging bytes. Never bind its path as a recent alias.
    private fun retainedReceipt(saved: DrawingSaveResult): DrawingRecovery? {
        val file = saved.source
        val jobs = File(context.noBackupFilesDir, "markup-jobs")
        if (file.canonicalFile.parentFile?.parentFile != jobs.canonicalFile) return null
        return DrawingRecovery.receipt(requireNotNull(file.parentFile), false)?.takeIf {
            it.file == file && it.target == saved.target.toString() && it.digest == saved.hash
        }
    }

    private fun savedCopy(saved: DrawingSaveResult): File {
        val allowed = DocumentAccess(context).snapshot()
        check(allowed(saved.target)) { "Çizim değişti." }
        val file = saved.source
        if (saved.retainedOutput) {
            check(retainedReceipt(saved) != null) { "Çizim değişti." }
        } else {
            val alias = Uri.fromFile(file)
            check(allowed(alias) && drawingOrigins.getString(alias.toString(), null) ==
                saved.target.toString()) { "Çizim değişti." }
        }
        return file
    }

    fun stage(
        uri: Uri, fallback: File?, input: File, sizeHint: Long, ram: RamScene?,
        ramSource: SceneInput?, retry: RamRetry? = null, saved: DrawingSaveResult? = null,
        active: () -> Boolean,
    ): Staged {
        if (retry != null) {
            require(ram != null && uri == (retry.copy?.let(Uri::fromFile) ?: retry.target))
        }
        if (saved != null) {
            check((retry?.target ?: uri) == saved.target &&
                drawingOrigins.getString(uri.toString(), uri.toString()) == saved.target.toString()) {
                "Çizim değişti."
            }
        }
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var usedFallback: File? = null
        val stream = try {
            contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
        } catch (e: Exception) {
            val copy = if (saved != null) savedCopy(saved) else {
                if (fallback?.isFile != true) throw e
                val alias = Uri.fromFile(fallback).toString()
                check(drawingOrigins.getString(alias, null) == uri.toString()) { "Çizim değişti." }
                fallback
            }
            usedFallback = copy
            copy.inputStream()
        }
        // Capture the routing prefix from the same stream we stage and hash, including short reads.
        val header = ByteArray(21)
        stream.use { src ->
            (ram?.output(input) ?: input.outputStream()).use { dst ->
                // The provider size is a hint. Bound even an unknown stream by
                // actual free storage or the volatile workspace allowance.
                val reserve = 16L shl 20
                val capacity = if (ram == null) input.usableSpace - reserve else ram.inputBudget
                var nextSpaceCheck = 4L shl 20
                val buf = ByteArray(if (sizeHint in 1..65536L) 65536 else 256 * 1024)
                while (true) {
                    if (!active()) throw java.util.concurrent.CancellationException()
                    val n = src.read(buf)
                    if (n < 0) break
                    if (size < header.size) {
                        buf.copyInto(header, size.toInt(), 0, minOf(n, header.size - size.toInt()))
                    }
                    if (n == 0) throw java.io.IOException("DWG okunamadı.")
                    if (n > capacity - size) {
                        if (ram != null) throw SceneMemoryException()
                        throw java.io.IOException("Cihazda yeterli boş alan yok.")
                    }
                    size += n
                    if (ram == null && size >= nextSpaceCheck) {
                        if (input.usableSpace < reserve + n) throw java.io.IOException("Cihazda yeterli boş alan yok.")
                        nextSpaceCheck = size + (4L shl 20)
                    }
                    hash.update(buf, 0, n)
                    dst.write(buf, 0, n)
                }
            }
        }
        if (!active()) throw java.util.concurrent.CancellationException()
        ram?.seal(input)
        if (size < 6) throw java.io.EOFException()
        val signature = String(header, 0, 6, Charsets.US_ASCII)
        if (!signature.startsWith("AC10") && !signature.startsWith("AC1."))
            error("Geçerli DWG imzası bulunamadı")
        val originalHash = hash.digest().digestHex()
        if (saved != null) {
            check(originalHash == saved.hash) { "Dosya değişmiş. Yeniden açın." }
            if (usedFallback != null) savedCopy(saved)
        }
        if (retry != null) {
            check(retry.hash == null || retry.hash == originalHash) { "Dosya değişmiş. Yeniden açın." }
            if (retry.copy != null) {
                check(drawingOrigins.getString(uri.toString(), null) == retry.target.toString()) { "Çizim değişti." }
            }
        }
        // Bind font metadata to the actual byte source, even for an expired grant.
        val backing = usedFallback ?: uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
            ?: context.providerDrawingFile(uri)
        val fontData = if (ram == null) {
            if (backing != null) CadTextGlyphs.copySidecar(backing, input)
            CadTextGlyphs.sidecar(input).let {
                if (it.isFile && CadTextGlyphs.matches(it, originalHash)) it
                else { it.delete(); null }
            }
        } else if (backing != null) {
            val sidecar = CadTextGlyphs.sidecar(backing)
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
        val tryExternal = tryExternalReader(signature, size, header)
        return Staged(originalHash, key, size, usedFallback.takeUnless { saved?.retainedOutput == true }, tryExternal)
    }

    fun rememberSource(
        uri: Uri, source: Source, input: File, staged: Staged, saved: DrawingSaveResult? = null,
    ): Pair<File, Uri> {
        val (name, _, priorOrigin, aliases) = source
        val originalHash = staged.hash
        staged.fallbackFile?.let { file ->
            check(drawingOrigins.getString(Uri.fromFile(file).toString(), null) == priorOrigin &&
                priorOrigin == uri.toString()) { "Çizim değişti." }
        }
        val durable =
            recentDrawings.rememberVersion(
                name,
                input,
                originalHash,
                aliases,
                staged.fallbackFile ?: uri.path?.takeIf { uri.scheme == "file" }?.let(::File),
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
        // An optional receipt update must never fail the open or discard the backup.
        if (saved?.retainedOutput == true && saved.target == saveTarget && saved.hash == originalHash) {
            runCatching {
                val item = retainedReceipt(saved) ?: return@runCatching
                if (CadTextGlyphs.sha256(durable.file) == originalHash) {
                    item.markRecovered()
                    DrawingRecovery.changes.value++
                }
            }
        }
        return durable.file to saveTarget
    }
}
