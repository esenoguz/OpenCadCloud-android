package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

internal data class DrawingSaveRequest(
    val source: File, val opened: Uri, val target: Uri, val name: String,
    val rect: DoubleArray, val note: String, val color: Int, val handle: Long,
    val delete: Boolean, val drawing: Boolean, val batch: List<MarkupWrite>,
    val binding: DraftBinding?, val submitted: List<MarkupDraft>,
    val savedText: Boolean = false,
)
internal data class DrawingSaveResult(val target: Uri, val source: File, val hash: String, val message: String)

internal enum class DraftMutation(val slot: String, val fields: List<String>) {
    PEN("pen", listOf("strokes", "erasedPenHandles")),
    TABLE("coordinates", listOf("points")),
    COMMAND("edit", listOf("command")),
    TEXT("mtext", emptyList()),
    MARKUP("markup", listOf("points", "note", "editing"));

    // Only the command editor persists the selected DWG handle in its draft.
    fun consumedFields(handle: Long, draftHandle: Long?): List<String> = when {
        this == COMMAND && handle != draftHandle -> emptyList()
        handle != 0L && this != COMMAND -> emptyList()
        else -> fields
    }
}

/** Application-owned transaction. UI disposal cannot cancel verification or publication. */
internal object DrawingSaveCoordinator {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val draftSlots = listOf("measure", "area", "coordinates", "markup", "edit", "pen", "mtext")

    private fun prepareDraftCommit(app: Context, request: DrawingSaveRequest, hash: String) {
        val binding = request.binding ?: return
        val mutation = when {
            request.savedText || request.submitted.firstOrNull()?.mtext == true -> DraftMutation.TEXT
            request.drawing && request.batch.isNotEmpty() -> DraftMutation.PEN
            request.drawing && request.note.startsWith("7 ") -> DraftMutation.TABLE
            request.drawing -> DraftMutation.COMMAND
            else -> DraftMutation.MARKUP
        }
        val journal = DraftJournal(app, binding, mutation.slot)
        if (request.submitted.isNotEmpty()) journal.prepareCommit(hash, request.submitted)
        else journal.prepareCurrentCommit(hash, mutation, request.handle)
        for (inactive in draftSlots - mutation.slot) {
            DraftJournal(app, binding, inactive).prepareCommit(hash, emptyList())
        }
    }

    private fun redirectDrafts(
        app: Context, request: DrawingSaveRequest, target: Uri, secondary: SaveFollowUps,
    ) {
        secondary.attempt("Kayıt konumu hatırlanamadı.") {
            val origins = app.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
            val aliases = origins.all.filterValues { it == request.target.toString() }.keys
            val editor = origins.edit()
            val redirects = aliases + listOf(request.opened.toString(), request.target.toString(),
                Uri.fromFile(request.source).toString())
            redirects.forEach { editor.putString(it, target.toString()) }
            check(editor.commit())
        }
        val binding = request.binding ?: return
        for (slot in draftSlots) {
            secondary.attempt("Bazı taslaklar aktarılamadı.") {
                DraftJournal(app, binding, slot).copyTo(target.toString())
            }
        }
    }

    private fun publishVerified(
        app: Context, request: DrawingSaveRequest, output: File, sourceHash: String, hash: String,
    ): DrawingSaveResult {
        val (fallback, saveProblem) = DrawingSaveFallback.commitOrKeepLocal(
            output, hash, request.name, DrawingSync(app).recoveryStore(request.target),
        ) { MarkupCommit(app).replace(request.target, output, sourceHash, hash) }
        // Publication is irrevocable. A failed follow-up must not result in duplicate edits.
        val target = fallback?.let(Uri::fromFile) ?: request.target
        val secondary = SaveFollowUps()
        val local = target.path?.takeIf { target.scheme == "file" }?.let(::File)
        if (local != null) secondary.attempt("Yazı tipi verileri güncellenemedi.") {
            CadTextGlyphs.copySidecar(output, local)
        }
        var updated = local ?: output
        if (fallback != null) {
            // Never retry the original, even if it is also the resume file.
            redirectDrafts(app, request, target, secondary)
        } else {
            secondary.attempt("Son dosyalar kopyası güncellenemedi.") {
                if (request.source.canonicalFile != local?.canonicalFile) {
                    // Never mutate a previous recovery job in place.
                    check(request.source.parentFile?.parentFile != output.parentFile?.parentFile)
                    MarkupCommit.replaceFile(request.source, output, sourceHash, hash)
                    updated = local ?: request.source
                    CadTextGlyphs.copySidecar(output, request.source)
                }
            }
            secondary.attempt("Bulut eşitlemesi sıraya alınamadı.") {
                DrawingSync(app).enqueue(target, request.name, output, linkedOnly = true)
            }
        }
        return DrawingSaveResult(target, updated, hash, secondary.message(saveProblem))
    }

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
            var keepVerifiedCopy = false
            fun finish(result: DrawingSaveResult?, problem: Throwable?) {
                runCatching {
                    if (!keepVerifiedCopy) folder.deleteRecursively()
                    else {
                        val retained = setOf("verified.json", "output.dwg", "output.dwg.cad.json")
                        folder.listFiles()?.filterNot { it.name in retained }?.forEach { it.deleteRecursively() }
                    }
                }
                DrawingRecovery.finish(folder)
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
                val packet = MarkupBatchPacket.encode(signature, request.drawing, request.batch)
                check(request.binding?.revision == sourceHash) {
                    "Dosya değişmiş. Yeniden açın."
                }
                val metadata = CadTextGlyphs.sidecar(request.source)
                    .takeIf { it.isFile && CadTextGlyphs.matches(it, sourceHash) }?.let(CadTextGlyphs::read)
                val history = if (request.drawing || request.savedText) null else runCatching {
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
                            prepareDraftCommit(app, request, hash)
                            // A process death after this point leaves a verified, independently
                            // recoverable DWG. Unverified writer scratch is never offered.
                            FileOutputStream(output, true).use { it.fd.sync() }
                            check(DrawingSync(app).canAccessOriginal(request.target)) {
                                "Bu çizimin hesabına yeniden giriş yapın."
                            }
                            DrawingRecovery.prepare(output, request.target, hash)
                            keepVerifiedCopy = true
                            val result = publishVerified(app, request, output, sourceHash, hash)
                            keepVerifiedCopy = result.source == output
                            if (result.target == request.target) runCatching {
                                history?.archive(sourceHash, File(folder, "markups.json"))
                            }
                            finish(result, null)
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
                    if (request.batch.isNotEmpty())
                        writer.batch(folder, request.batch, request.drawing, packet, io, done = complete)
                    else if (request.drawing)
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

internal class SaveFollowUps {
    private val warnings = linkedSetOf<String>()
    val failed get() = warnings.isNotEmpty()

    fun attempt(warning: String, action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            warnings.add(warning)
        }
    }

    fun message(fallbackReason: String?): String {
        val summary = when {
            fallbackReason != null -> ui("Dosyalarım’a kaydedildi.") + " " + uiMessage(fallbackReason)
            failed -> ui("DWG kaydedildi.")
            else -> ""
        }
        return (listOf(summary) + warnings.map(::uiMessage)).joinToString(" ")
    }
}
