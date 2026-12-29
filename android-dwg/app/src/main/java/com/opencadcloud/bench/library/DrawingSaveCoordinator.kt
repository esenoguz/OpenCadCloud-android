package com.opencadcloud.bench

import android.content.Context
import com.opencadcloud.acadrust.CadEngine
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
    val sessionGeneration: Long = CloudSessionStore.changes.value,
    val indexedScene: Boolean = false,
    val editBudget: CompactEditBudget = CompactEditBudget(),
    val visibleLayer: Long = 0L,
    val priorMarkups: String? = null,
    val jobId: java.util.UUID = java.util.UUID.randomUUID(),
)
internal fun DrawingSaveRequest.planLine(allowInherited: Boolean = false): DoubleArray? {
    if (!drawing || savedText || batch.isNotEmpty() || submitted.isNotEmpty() ||
        (color !in markupPalette && !(allowInherited && handle > 0 && color == BY_LAYER))) return null
    return parsePlanLine(note, handle, delete)
}

internal fun parsePlanLine(note: String, handle: Long = 0L, delete: Boolean = false): DoubleArray? {
    if (handle < 0L || (delete && handle == 0L) || note.length > 256 || !note.endsWith('\n')) return null
    val fields = note.dropLast(1).split(' ')
    if (fields.size != 8 || fields[0] != DraftTool.LINE.ordinal.toString() ||
        fields[1] != "0" || fields[3] != "2" || fields.any { field ->
            field.any { it !in '0'..'9' && it !in "-+.Ee" }
        }) return null
    val height = fields[2].toDoubleOrNull() ?: return null
    if (!height.isFinite() || height <= 0.0) return null
    val xy = DoubleArray(4) { fields[it + 4].toDoubleOrNull()?.takeIf { n -> n in -1e8..1e8 } ?: return null }
    if (kotlin.math.hypot(xy[2] - xy[0], xy[3] - xy[1]) < 1e-8) return null
    // A delete carries the original catalog endpoints through JNI.
    return xy
}

internal fun planPenBatch(batch: List<MarkupWrite>, indexed: Boolean = false): ByteArray? {
    if (batch.size !in 1..DraftSession.MAX_MARKUPS) return null
    val payload = StringBuilder()
    for (item in batch) {
        if (item.color !in markupPalette || item.erasePenHandle < 0 ||
            !item.note.startsWith("1 0 ") || item.note.count { it == '\n' } != 1) return null
        val style = item.note.substringAfter('\n')
        if (item.erasePenHandle != 0L) {
            if (style != "ERASE_PEN") return null
        } else if (!style.startsWith("PEN ") && !style.startsWith("PENWIDTHS ")) return null
        if (payload.isNotEmpty()) payload.append('\n')
        payload.append(item.color).append(' ').append(item.erasePenHandle).append(' ').append(item.note)
        if (indexed && item.cutFrom != 0L) {
            if (item.erasePenHandle != 0L || item.cutFrom < 0 || batch.none { it.erasePenHandle == item.cutFrom }) return null
            payload.append(" FROM_PEN ").append(item.cutFrom)
        }
        if (payload.length > MARKUP_PAYLOAD_LIMIT) return null
    }
    return payload.toString().toByteArray(Charsets.UTF_8)
}

private fun compactLegacy(signature: String, size: Long) = when (signature) {
    "AC1015", "AC1018", "AC1021" -> size in 21L..DecoderMemory.EXTERNAL_EDIT_BYTES
    else -> false
}

internal fun supportsExternalEdit(signature: String, size: Long) =
    compactLegacy(signature, size) ||
        (size in 6L..DecoderMemory.EXTERNAL_EDIT_BYTES && MarkupVersions.supports(signature))

internal fun externalPenBatch(signature: String, size: Long, items: List<MarkupWrite>): ByteArray? {
    if (!supportsExternalEdit(signature, size)) return null
    return planPenBatch(items)?.takeIf { it.size in 1..MARKUP_PAYLOAD_LIMIT }
}

internal class ExternalMarkup(val kind: Kind, val payload: ByteArray) {
    enum class Kind { PEN, BOX_ADD, BOX_CHANGE, CLOUD, DIMENSION, TABLE, POLYLINE }
}

internal fun validBlockCommand(markup: ExternalMarkup?, line: DoubleArray?): Boolean {
    // LINE coordinates travel separately from the binary markup packet.
    if (line != null) return markup == null && line.size == 4
    return markup?.blockKind() != null
}

internal fun indexedPens(items: List<MarkupWrite>): ExternalMarkup? {
    // Keep erasures and their FROM_PEN replacements in one indexed transaction.
    val payload = planPenBatch(items, indexed = true) ?: return null
    if (payload.size !in 1..MARKUP_PAYLOAD_LIMIT) return null
    return ExternalMarkup(ExternalMarkup.Kind.PEN, payload)
}

private fun DrawingSaveRequest.newBoxes(): ByteArray? {
    if (!drawing || savedText || handle != 0L || delete) return null
    return when {
        batch.isNotEmpty() -> planBoxBatch(batch)
        submitted.isEmpty() -> planStandaloneText(note, color)
        else -> null
    }
}

private fun DrawingSaveRequest.blockMarkup(): ExternalMarkup? {
    if (savedText) {
        if (submitted.isNotEmpty()) return null
        return planBoxChange()?.let { ExternalMarkup(ExternalMarkup.Kind.BOX_CHANGE, it) }
    }
    if (!drawing) {
        return planCloudBatch(System.currentTimeMillis() / 1000)?.let {
            ExternalMarkup(ExternalMarkup.Kind.CLOUD, it)
        }
    }
    planDimension()?.let { return ExternalMarkup(ExternalMarkup.Kind.DIMENSION, it) }
    planTable()?.let { return ExternalMarkup(ExternalMarkup.Kind.TABLE, it) }
    sourcePath(allowInherited = true)?.let { return ExternalMarkup(ExternalMarkup.Kind.POLYLINE, it) }
    if (handle != 0L || delete) return null
    if (submitted.isEmpty()) {
        indexedPens(batch)?.let { return it }
    }
    // The box editor submits one draft for each MTEXT/frame pair.
    if (submitted.isNotEmpty() && (submitted.size * 2 != batch.size || submitted.any { !it.mtext })) return null
    return newBoxes()?.let { ExternalMarkup(ExternalMarkup.Kind.BOX_ADD, it) }
}

internal fun externalMarkup(
    signature: String, size: Long, catalogKey: String?, pen: ByteArray?, boxes: ByteArray?, change: ByteArray?,
    cloud: ByteArray? = null, dimension: ByteArray? = null, table: ByteArray? = null, path: ByteArray? = null,
): ExternalMarkup? {
    if (catalogKey != null || !supportsExternalEdit(signature, size)) return null
    val command = listOfNotNull(
        pen?.let { ExternalMarkup(ExternalMarkup.Kind.PEN, it) },
        boxes?.let { ExternalMarkup(ExternalMarkup.Kind.BOX_ADD, it) },
        change?.let { ExternalMarkup(ExternalMarkup.Kind.BOX_CHANGE, it) },
        cloud?.let { ExternalMarkup(ExternalMarkup.Kind.CLOUD, it) },
        dimension?.let { ExternalMarkup(ExternalMarkup.Kind.DIMENSION, it) },
        table?.let { ExternalMarkup(ExternalMarkup.Kind.TABLE, it) },
        path?.let { ExternalMarkup(ExternalMarkup.Kind.POLYLINE, it) },
    ).singleOrNull() ?: return null
    return command.takeIf { it.payload.size in 1..MARKUP_PAYLOAD_LIMIT }
}

internal data class DrawingSaveResult(
    val target: Uri, val source: File, val hash: String, val message: String,
    val retainedOutput: Boolean,
    val indexedCopy: Boolean = false,
    val keepRecoveryJob: Boolean = retainedOutput,
) {
    // Private recovery jobs are never valid tab sources or external open targets.
    val resumeUri: Uri get() = if (retainedOutput) target else Uri.fromFile(source)
}

// A stopped task can outlive the writer process. Keep one private receipt
// for the single-task activity. Never resolve a copy by name or digest alone.
internal object IndexedSaveReceipt {
    private fun receipt(app: Context) =
        android.util.AtomicFile(File(app.noBackupFilesDir, "last-indexed-save.json"))

    fun record(app: Context, request: DrawingSaveRequest, result: DrawingSaveResult) {
        val data = org.json.JSONObject()
            .put("source", Uri.fromFile(request.source).toString())
            .put("origin", request.opened.toString())
            .put("name", result.source.name)
            .put("hash", result.hash)
        receipt(app).commitContents { it.write(data.toString().toByteArray()) }
    }

    fun matches(data: org.json.JSONObject, token: String, source: String): Boolean {
        val name = data.optString("name")
        return token.length == 36 && name.startsWith("$token-") && name.withoutCopyId() != name &&
            name.endsWith(".dwg") && name == File(name).name && '\\' !in name &&
            data.optString("source") == source && data.optString("hash").matches(Regex("[a-f0-9]{64}"))
    }

    fun restore(app: Context, token: String, source: String, allowed: (Uri) -> Boolean): DrawingSaveResult? =
        runCatching {
            val marker = receipt(app)
            if (marker.baseFile.length() !in 1..65536) return null
            val data = org.json.JSONObject(String(marker.readFully(), Charsets.UTF_8))
            if (!matches(data, token, source)) return null
            val origin = Uri.parse(data.getString("origin"))
            if (!allowed(origin)) return null
            val hash = data.getString("hash")
            val local = DrawingSync(app).recoveryStore(origin).recoveryTarget(data.getString("name"), hash)
            val target = Uri.fromFile(local)
            if (!allowed(target) || !local.isFile) return null
            // The normal saved-open path checks the hash while staging the file.
            DrawingSaveResult(target, local, hash, "", retainedOutput = false, indexedCopy = true)
        }.getOrNull()
}

internal enum class DraftMutation(val slot: String, val fields: List<String>) {
    PEN("pen", listOf("strokes", "erasedPenHandles", "penAdds", "penUndo")),
    TABLE("coordinates", listOf("points", "importedZ", "placement")),
    TABLE_EDIT("coordinate-edits", emptyList()),
    COMMAND("edit", listOf("command")),
    TEXT("mtext", emptyList()),
    MARKUP("markup", listOf("points", "note", "editing"));

    // Existing cloud edits also need an exact content and position match in DraftJournal.
    fun consumedFields(handle: Long, draftHandle: Long?): List<String> = when {
        this == TABLE_EDIT && handle > 0L -> listOf(tableDraftKey(handle))
        this == COMMAND && handle != draftHandle -> emptyList()
        handle != 0L && this != COMMAND -> emptyList()
        else -> fields
    }
}

/** Application-owned transaction. UI disposal cannot cancel verification or publication. */
internal object DrawingSaveCoordinator {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val draftSlots = listOf("measure", "area", "coordinates", "coordinate-edits", "markup", "edit", "pen", "mtext")

    private fun prepareDraftCommit(app: Context, request: DrawingSaveRequest, hash: String) {
        val binding = request.binding ?: return
        val mutation = when {
            request.savedText || request.submitted.firstOrNull()?.mtext == true -> DraftMutation.TEXT
            request.drawing && request.batch.isNotEmpty() -> DraftMutation.PEN
            request.drawing && request.note.startsWith("7 ") ->
                if (request.handle == 0L) DraftMutation.TABLE else DraftMutation.TABLE_EDIT
            request.drawing -> DraftMutation.COMMAND
            else -> DraftMutation.MARKUP
        }
        val journal = DraftJournal(app, binding, mutation.slot)
        if (request.submitted.isNotEmpty()) journal.prepareCommit(hash, request.submitted, request.jobId.toString())
        else journal.prepareCurrentCommit(hash, mutation, request)
        for (inactive in draftSlots - mutation.slot) {
            DraftJournal(app, binding, inactive).prepareCommit(hash, emptyList())
        }
    }

    internal fun redirectDrafts(
        publication: DrawingPublication,
        app: Context, request: DrawingSaveRequest, target: Uri, secondary: SaveFollowUps, hash: String? = null,
    ) {
        val binding = request.binding ?: return
        secondary.attempt("Bazı taslaklar aktarılamadı.") {
            DraftJournal.copySlots(app, binding, draftSlots, target.toString(), hash?.takeIf { publication.independent })
            // If a slot cannot follow the fork, keep the original reachable.
            secondary.attempt("Kayıt konumu hatırlanamadı.") {
                publication.redirectOrigins(app, request.target, request.opened, request.source)
            }
        }
    }

    private fun copyRecoveryPhotos(
        app: Context, binding: DraftBinding, target: Uri, expectedSession: String?, generation: Long,
    ) {
        val sessions = CloudSessionStore(app)
        check(CloudSessionStore.changes.value == generation && sessions.sessionRevision() == expectedSession)
        val account = if (expectedSession == null) "" else {
            val session = org.json.JSONObject(checkNotNull(sessions.load()))
            val owner = session.getString("account")
            val base = session.getString("base")
            check(owner.isNotBlank() && base.isNotBlank() && session.getLong("expires") > System.currentTimeMillis())
            "$base/$owner"
        }
        val photos = DrawingPhotoStore(app, account, binding.uri)
        photos.copyForRecovery(app.photoDrawingKey(account, target.toString())) { publish ->
            if (expectedSession == null) sessions.publishLocal(generation, publish)
            else sessions.publishIfCurrent(expectedSession, publish)
        }
    }

    private fun publishVerified(
        app: Context, request: DrawingSaveRequest, output: File, sourceHash: String, hash: String,
        expectedSession: String?, saveLink: Result<DrawingSync.SaveLink?>, indexedName: String?, upgrade: Boolean,
    ): DrawingSaveResult {
        // Our own provider exposes the same library file as My Files. Atomic replacement
        // detaches any hard-linked snapshot without changing the original grant or sync URI.
        var providerFile: File? = null
        val store = DrawingSync(app).recoveryStore(request.target)
        val publication = if (upgrade) {
            // A version upgrade must never replace or rebind the legacy original.
            check(output.inputStream().use { input ->
                val signature = ByteArray(6)
                input.read(signature) == 6 && String(signature, Charsets.US_ASCII) == "AC1032"
            })
            val local = store.saveRecovery(request.name, output, hash, requireNotNull(indexedName))
            check(CadTextGlyphs.sha256(local) == hash) { "Yerel kayıt doğrulanamadı." }
            DrawingPublication(local, "DWG 2018 kopyası oluşturuldu. Orijinal dosya korundu.", independent = true)
        } else DrawingSaveFallback.commitOrKeepLocal(
            output, hash, request.name, store, indexedName,
        ) {
            DrawingSync.withPublication(request.target) {
                providerFile = app.providerDrawingFile(request.target)
                val destination = providerFile?.let(Uri::fromFile) ?: request.target
                MarkupCommit(app).replace(destination, output, sourceHash, hash)
            }
        }
        val (fallback, saveProblem) = publication
        // Publication is irrevocable. A failed follow-up must not result in duplicate edits.
        val target = fallback?.let(Uri::fromFile) ?: request.target
        val secondary = SaveFollowUps()
        val local = target.path?.takeIf { target.scheme == "file" }?.let(::File)
        val fontTarget = local ?: providerFile
        if (fontTarget != null) secondary.copyFonts(output, fontTarget)
        var updated = local ?: output
        if (fallback != null) {
            // Never retry the original, even if it is also the resume file.
            redirectDrafts(publication, app, request, target, secondary, hash)
            request.binding?.let { binding ->
                secondary.attempt(ui("Fotoğraf pinleri") + " · " + ui("Yeni kopya oluşturulamadı.")) {
                    copyRecoveryPhotos(app, binding, target, expectedSession, request.sessionGeneration)
                }
            }
        } else {
            secondary.attempt("Son dosyalar kopyası güncellenemedi.") {
                if (request.source.canonicalFile != fontTarget?.canonicalFile) {
                    // Never mutate a previous recovery job in place.
                    check(request.source.parentFile?.parentFile != output.parentFile?.parentFile)
                    MarkupCommit(app).replaceLocal(request.source, output, sourceHash, hash)
                    updated = local ?: request.source
                    secondary.copyFonts(output, request.source)
                }
            }
            secondary.attempt("Bulut eşitlemesi sıraya alınamadı.") {
                val link = saveLink.getOrThrow() ?: return@attempt
                val verified = requireNotNull(request.binding).copy(revision = hash)
                DrawingSync(app).enqueue(target, request.name, output, linkedOnly = true,
                    expected = DisplayedShare(verified, request.sessionGeneration), savedLink = link)
            }
        }
        return DrawingSaveResult(target, updated, hash, secondary.message(saveProblem), updated == output,
            indexedCopy = publication.independent, keepRecoveryJob = updated == output || secondary.needsFontRecovery)
    }

    @Volatile var pending: CompletableFuture<DrawingSaveResult>? = null
        private set

    @Synchronized fun save(context: Context, request: DrawingSaveRequest): CompletableFuture<DrawingSaveResult> {
        check(pending == null) { "Önceki kaydın tamamlanmasını bekleyin." }
        val app = context.applicationContext
        val expectedSession = CloudSessionStore(app).sessionRevision()
        val future = CompletableFuture<DrawingSaveResult>()
        pending = future
        io.execute {
            // Active preservation inputs/output must survive Android's low-storage cache eviction.
            val folder = File(app.noBackupFilesDir, "markup-jobs/${request.jobId}")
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
                // Identical blank drawings share a revision. A redirected alias must
                // never apply this tab's command to a different document.
                check(request.binding?.uri == request.opened.toString() && request.opened == request.target) {
                    "Dosya değişmiş. Yeniden açın."
                }
                // A failed cloud lookup must never discard a local edit.
                val saveLink = runCatching {
                    DrawingSync(app).captureSaveLink(request.target, expectedSession, request.sessionGeneration)
                }
                check(folder.mkdirs())
                val copy = File(folder, "input.dwg")
                val sourceHash = stageBoundDrawing(request.source, copy, requireNotNull(request.binding))
                val signature = copy.inputStream().use { input ->
                    String(ByteArray(6).also { check(input.read(it) == 6) }, Charsets.US_ASCII)
                }
                val size = copy.length()
                val upgrade = pre2000Drawing(signature)
                val indexedLegacy = upgrade || DecoderMemory.indexedLegacy(signature, size)
                val legacy = indexedLegacy || compactLegacy(signature, size)
                require(legacy || MarkupVersions.supports(signature)) {
                    "Bu DWG sürümünde güvenli kayıt henüz desteklenmiyor. Orijinal dosya korundu."
                }
                val catalogKey = if (legacy) null else trustedPlan(app, sourceHash)
                val metadata = CadTextGlyphs.matchingMetadata(CadTextGlyphs.sidecar(request.source), sourceHash)
                val indexedAllowed = catalogKey == null && (indexedLegacy || MarkupVersions.supports(signature))
                val blockInput = indexedAllowed && (upgrade || DecoderMemory.blockEdit(size, request.indexedScene))
                val blockCommand = if (blockInput) request.blockMarkup() else null
                val blockLine = if (blockInput && blockCommand == null) request.planLine(allowInherited = true) else null
                check(!blockInput || validBlockCommand(blockCommand, blockLine)) { UNSUPPORTED_DWG_SAVE }
                val eligible = blockInput || (catalogKey == null && supportsExternalEdit(signature, size))
                val rustRequest = request.takeIf { !blockInput && (catalogKey != null || eligible) }
                val xy = blockLine ?: rustRequest?.planLine(allowInherited = catalogKey == null)
                val pen = when {
                    rustRequest == null || !request.drawing -> null
                    catalogKey != null -> planPenBatch(request.batch)
                    !request.savedText && request.submitted.isEmpty() && request.handle == 0L && !request.delete ->
                        externalPenBatch(signature, size, request.batch)
                    else -> null
                }
                val boxes = if (pen == null) rustRequest?.newBoxes() else null
                val change = rustRequest?.planBoxChange()
                val dimension = rustRequest?.planDimension()
                val table = rustRequest?.planTable()
                val cloud = rustRequest?.planCloudBatch(System.currentTimeMillis() / 1000)
                val path = rustRequest?.sourcePath(allowInherited = catalogKey == null)
                val external = blockCommand ?: externalMarkup(signature, size, catalogKey, pen, boxes, change,
                    cloud, dimension, table, path)
                // The indexed codec selects serialization only. Both writers commit to the
                // opened destination and reserve a separate file for failed publication.
                val indexedWriter = blockInput || (indexedAllowed && external != null && request.editBudget.exceeded(
                    external.kind, request.handle, request.delete, request.batch, request.note,
                ))
                val archiveMarkups = !upgrade && !request.drawing && !request.savedText
                val historySession = if (archiveMarkups || indexedWriter) runCatching {
                    CloudSessionStore(app).markupSession(expectedSession, request.sessionGeneration)
                }.getOrNull() else null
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
                            val indexedName = when {
                                upgrade -> independentDrawingName("2018-" + request.name, folder.name)
                                indexedWriter -> independentDrawingName(request.name, folder.name)
                                else -> null
                            }
                            DrawingRecovery.prepare(output, request.target, hash, indexedName)
                            keepVerifiedCopy = true
                            val result = publishVerified(app, request, output, sourceHash, hash, expectedSession, saveLink, indexedName, upgrade)
                            if (result.indexedCopy) runCatching {
                                IndexedSaveReceipt.record(app, request, result)
                            }
                            keepVerifiedCopy = result.keepRecoveryJob
                            if (historySession != null && (result.indexedCopy || (archiveMarkups && result.target == request.target))) runCatching {
                                val history = historySession.history(app, result.target.toString())
                                if (result.indexedCopy) history.inherit(historySession.history(app, request.target.toString()), hash)
                                if (archiveMarkups && historySession.current()) {
                                    val cached = request.priorMarkups
                                    if (cached != null) history.archive(sourceHash, cached.toByteArray())
                                    else history.archive(sourceHash, File(folder, "markups.json"))
                                }
                            }
                            finish(result, null)
                        } catch (e: Exception) { finish(null, e) }
                    }
                }
                // History is optional and cannot invalidate a verified save.
                val complete: (String?) -> Unit = { problem ->
                    if (problem != null || !archiveMarkups || historySession == null || request.priorMarkups != null) publish(problem)
                    else main.post {
                        try { MarkupWriter(app, catalogKey, indexedScene = indexedWriter).list(folder) { publish(null) } }
                        catch (_: Exception) { publish(null) }
                    }
                }
                val hasPlanCommand = xy != null || path != null || pen != null || boxes != null ||
                    change != null || cloud != null || table != null || dimension != null
                val out = if (catalogKey != null && hasPlanCommand) {
                    val data = copy.readBytes()
                    try {
                        when {
                            path != null -> CadEngine.planPath(data, path)
                            dimension != null -> CadEngine.dimension(data, dimension)
                            table != null -> CadEngine.table(data, table)
                            cloud != null -> CadEngine.cloudBatch(data, cloud)
                            change != null -> CadEngine.boxChange(data, change)
                            boxes != null -> CadEngine.boxBatch(data, boxes)
                            pen != null -> CadEngine.penBatch(data, pen)
                            xy != null && request.handle > 0L -> CadEngine.changePlanLine(data, if (request.delete) 5 else 4, request.handle, xy, request.color)
                            else -> CadEngine.draftLine(data, requireNotNull(xy), request.color)
                        }
                    } catch (failure: UnsupportedOperationException) {
                        // Only the pre-serialization capacity signal can redirect a trusted
                        // edit. The isolated writer must reapply it to the unchanged input.
                        if (failure.message != "OCC_PLAN_ENTITY_CAPACITY") throw failure
                        if (!BuildConfig.PRODUCTION) android.util.Log.i("OccWriter", "Plan capacity reached, using preservation writer")
                        null
                    } catch (failure: IllegalArgumentException) {
                        // The native rejection precedes staging and publication.
                        throw IllegalStateException("Kayıt doğrulanamadı. Orijinal dosya korundu.", failure)
                    }
                } else null
                if (out != null) {
                    val output = File(folder, "output.dwg")
                    check(output.createNewFile())
                    FileOutputStream(output).use { it.write(out); it.fd.sync() }
                    check(output.readBytes().contentEquals(out))
                    registerVerifiedPlan(app, out)
                    val kind = when {
                        path != null -> when {
                            request.delete -> "POLYLINE DELETE"
                            request.handle != 0L -> "POLYLINE EDIT"
                            else -> "POLYLINE"
                        }
                        dimension != null -> when {
                            request.delete -> "DIMENSION DELETE"
                            request.handle != 0L -> "DIMENSION EDIT"
                            else -> "DIMENSION"
                        }
                        table != null -> when {
                            request.delete -> "TABLE DELETE"
                            request.handle != 0L -> "TABLE EDIT"
                            else -> "TABLE"
                        }
                        cloud != null -> when {
                            request.delete -> "MARKUP DELETE"
                            request.handle != 0L -> "MARKUP EDIT"
                            else -> "MARKUP"
                        }
                        change != null -> if (request.delete) "MTEXT DELETE" else "MTEXT EDIT"
                        boxes != null -> "MTEXT"
                        pen != null -> "PEN"
                        request.delete -> "LINE DELETE"
                        request.handle > 0L -> "LINE EDIT"
                        else -> "LINE"
                    }
                    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccWriter", "ACadRust verified $kind")
                    complete(null)
                } else main.post {
                    try {
                        val editsGeometry = (external == null && xy != null) || external?.kind == ExternalMarkup.Kind.POLYLINE
                        val visibleLayer = if (eligible && catalogKey == null && editsGeometry && request.handle > 0L)
                            request.visibleLayer.coerceAtLeast(0L) else 0L
                        val writer = MarkupWriter(app, indexedScene = indexedWriter, visibleLayer = visibleLayer)
                        if (external != null) writer.external(folder, external, complete)
                        else if (request.batch.isEmpty() && request.drawing && eligible && xy != null)
                            writer.drawing(folder, request.note, request.color, complete, request.handle,
                                request.delete, allowExternalLine = true)
                        else complete(UNSUPPORTED_DWG_SAVE)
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
    var needsFontRecovery = false
        private set

    // Keep the revision-bound metadata available even when the UI can use the published DWG.
    fun copyFonts(output: File, destination: File) {
        try {
            CadTextGlyphs.copySidecar(output, destination)
        } catch (_: Exception) {
            warnings.add("Yazı tipi verileri güncellenemedi.")
            if (CadTextGlyphs.sidecar(output).isFile) needsFontRecovery = true
        }
    }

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
