package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

internal data class DrawingSaveRequest(
    val source: File, val opened: Uri, val target: Uri, val name: String,
    val rect: DoubleArray, val note: String, val color: Int, val handle: Long,
    val delete: Boolean, val drawing: Boolean, val batch: List<MarkupWrite>,
    val binding: DraftBinding?, val submitted: List<MarkupDraft>,
)
internal data class DrawingSaveResult(val target: Uri, val source: File, val hash: String, val message: String)

/** Application-owned transaction. UI disposal cannot cancel verification or publication. */
internal object DrawingSaveCoordinator {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var pending: CompletableFuture<DrawingSaveResult>? = null
        private set

    @Synchronized fun save(context: Context, request: DrawingSaveRequest): CompletableFuture<DrawingSaveResult> {
        check(pending == null) { "Önceki kaydın tamamlanmasını bekleyin." }
        val app = context.applicationContext
        val future = CompletableFuture<DrawingSaveResult>()
        pending = future
        io.execute {
            // Active preservation inputs/output must survive Android's low-storage cache eviction.
            val folder = File(app.noBackupFilesDir, "markup-jobs/${java.util.UUID.randomUUID()}")
            fun finish(result: DrawingSaveResult?, problem: Throwable?) {
                folder.deleteRecursively()
                synchronized(this) { if (pending === future) pending = null }
                if (problem != null) future.completeExceptionally(problem) else future.complete(result!!)
            }
            try {
                check(folder.mkdirs())
                val copy = File(folder, "input.dwg")
                request.source.copyTo(copy)
                val signature = copy.inputStream().use { input ->
                    String(ByteArray(6).also { check(input.read(it) == 6) }, Charsets.US_ASCII)
                }
                require(MarkupVersions.supports(signature)) {
                    "Bu DWG sürümünde güvenli kayıt henüz desteklenmiyor. Orijinal dosya korundu."
                }
                val sourceHash = CadTextGlyphs.sha256(copy)
                val metadata = CadTextGlyphs.sidecar(request.source)
                    .takeIf { it.isFile && CadTextGlyphs.matches(it, sourceHash) }?.let(CadTextGlyphs::read)
                val history = if (request.drawing) null else runCatching {
                    MarkupHistory(app.noBackupFilesDir, request.target.toString(), markupOwner(app))
                }.getOrNull()
                val publish: (String?) -> Unit = { problem ->
                    io.execute {
                        try {
                            check(problem == null) { problem!! }
                            check(CadTextGlyphs.sha256(copy) == sourceHash) { "Orijinal dosya doğrulanamadı." }
                            val output = File(folder, "output.dwg")
                            val hash = CadTextGlyphs.sha256(output)
                            metadata?.let {
                                it.put("sourceSha256", hash)
                                CadTextGlyphs.sidecar(output).writeText(it.toString())
                            }
                            request.binding?.let { binding ->
                                val table = request.drawing && request.note.startsWith("7 ")
                                val editingTable = table && request.handle != 0L
                                val mtext = request.submitted.firstOrNull()?.mtext == true
                                val pen = request.drawing && request.batch.isNotEmpty() && !mtext
                                val slotName = when {
                                    mtext -> "mtext"
                                    pen -> "pen"
                                    table -> "coordinates"
                                    request.drawing -> "edit"
                                    else -> "markup"
                                }
                                val journal = DraftJournal(app, binding, slotName)
                                if (pen) journal.prepareCurrentCommit(hash, listOf("strokes"))
                                else if (editingTable) journal.prepareCommit(hash, emptyList())
                                else if (request.submitted.isNotEmpty()) journal.prepareCommit(hash, request.submitted)
                                else journal.prepareCurrentCommit(hash, if (table) listOf("points") else if (request.drawing) listOf("command") else listOf("points", "note", "editing"))
                                for (slot in listOf("measure", "area", "coordinates", "markup", "edit", "pen", "mtext") - slotName)
                                    DraftJournal(app, binding, slot).prepareCommit(hash, emptyList())
                            }
                            val (fallback, saveProblem) = DrawingSaveFallback.commitOrKeepLocal(
                                output, hash, request.name, LocalDrawings(File(app.filesDir, "drawings")),
                            ) { MarkupCommit(app).replace(request.target, output, sourceHash, hash) }
                            val target = fallback?.let(Uri::fromFile) ?: request.target
                            if (fallback != null) {
                                val origins = app.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
                                val aliases = origins.all.filterValues { it == request.target.toString() }.keys
                                val editor = origins.edit()
                                (aliases + listOf(request.opened.toString(), request.target.toString(), Uri.fromFile(request.source).toString()))
                                    .forEach { editor.putString(it, target.toString()) }
                                check(editor.commit()) { "Dosya kaydedildi ancak kayıt konumu hatırlanamadı." }
                                request.binding?.let { binding ->
                                    for (slot in listOf("measure", "area", "coordinates", "edit", "markup", "pen", "mtext"))
                                        DraftJournal(app, binding, slot).copyTo(target.toString())
                                }
                            }
                            if (target.scheme == "file") CadTextGlyphs.copySidecar(output, File(target.path!!))
                            // Also update the durable resume source, including single edits and provider destinations.
                            if (request.source.canonicalFile != (if (target.scheme == "file") File(target.path!!).canonicalFile else null)) {
                                MarkupCommit.replaceFile(request.source, output, sourceHash, hash)
                                CadTextGlyphs.copySidecar(output, request.source)
                            }
                            val updated = if (target.scheme == "file") File(target.path!!) else request.source
                            val syncProblem = runCatching {
                                // Only a successfully committed original may advance its existing cloud version.
                                if (fallback == null)
                                    DrawingSync(app).enqueue(target, request.name, output, linkedOnly = true)
                            }.exceptionOrNull()
                            val message = when {
                                syncProblem != null -> "DWG kaydedildi; bulut: ${syncProblem.message}"
                                fallback != null -> "Değişiklikler Dosyalarım’a kaydedildi. $saveProblem"
                                else -> ""
                            }
                            if (fallback == null) runCatching {
                                history?.archive(sourceHash, File(folder, "markups.json"))
                            }
                            finish(DrawingSaveResult(target, updated, hash, message), null)
                        } catch (e: Exception) { finish(null, e) }
                    }
                }
                // History is optional and cannot invalidate a verified save.
                val complete: (String?) -> Unit = { problem ->
                    if (problem != null || history == null) publish(problem)
                    else main.post {
                        try { MarkupWriter(app).list(folder) { publish(null) } }
                        catch (_: Exception) { publish(null) }
                    }
                }
                main.post {
                    try {
                    val writer = MarkupWriter(app)
                    if (request.batch.isNotEmpty()) {
                        MarkupBatchWriter(io) { step, item, callback ->
                            main.post {
                                try {
                                    if (request.drawing) writer.drawing(step, item.note, item.color, callback)
                                    else writer.run(step, item.rect, item.note, item.color, callback)
                                } catch (e: Exception) { callback(e.message ?: "Toplu kayıt başlatılamadı.") }
                            }
                        }.run(folder, request.batch, complete)
                    } else if (request.drawing)
                        writer.drawing(folder, request.note, request.color, complete, request.handle, request.delete)
                    else if (request.handle == 0L)
                        writer.run(folder, request.rect, request.note, request.color, complete)
                    else writer.change(folder, request.rect, request.note, request.handle, request.delete, request.color, complete)
                    } catch (e: Exception) { complete(e.message ?: "Kayıt başlatılamadı.") }
                }
            } catch (e: Exception) { finish(null, e) }
        }
        return future
    }
}
