package com.opencadcloud.bench

import android.content.Intent
import android.net.Uri
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs
import com.opencadcloud.bench.session.DrawingRequests
import com.opencadcloud.bench.session.DrawingSession
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

// Keep only the transaction, never the Activity or a drawing scene. A saved
// Bundle can predate publication even when the writer finishes before onDestroy.
internal class DrawingSaveResume : androidx.lifecycle.ViewModel() {
    class Pending(val tab: DocumentTab, future: java.util.concurrent.CompletableFuture<DrawingSaveResult>,
                  val token: String = java.util.UUID.randomUUID().toString()) {
        val outcome = kotlinx.coroutines.CompletableDeferred<Result<DrawingSaveResult>>()
        init {
            future.whenComplete { result, error ->
                outcome.complete(if (error == null) Result.success(result) else Result.failure(error))
            }
        }
    }
    var pending: Pending? = null

    fun find(token: String?, tabs: DocumentTabs) =
        pending?.takeIf { it.token == token && it.tab == tabs.current }
}

class MainActivity : ComponentActivity() {
    private val saveResume by viewModels<DrawingSaveResume>()
    private var saveToken: String? = null
    private var restoringTabs: DocumentTabs? = null
    private var decoder: DecodeConnection? = null

    private fun finishOpen() {
        // Only documentReady clears the saved-frame guard. On terminal failure
        // the commit still succeeded, but the old handles cannot edit its bytes.
        if (session.awaitingSavedFrame) {
            val notice = localMessage.ifEmpty { ui("DWG kaydedildi.") }
            saving = false
            closeDrawing(keepTabs = true)
            localMessage = "$notice ${ui("Çizimi yeniden açın.")}"
        } else if (scene == null) {
            drawing?.clear()
        } else {
            drawing?.hideTabFrame()
        }
        markupPresented?.also {
            markupPresented = null
            it()
        }
    }

    private fun releaseDecoder(success: Boolean = false) {
        val job = decoder ?: return
        decoder = null
        job.finish(success)
    }

    private var status by mutableStateOf("DWG seçerek başlayın")
    private var filename by mutableStateOf("OpenCadCloud · Motor testi")
    private var metrics by mutableStateOf("")
    private var rendererFailed by mutableStateOf(false)
    private val supportsVulkan by lazy {
        packageManager.hasSystemFeature("android.hardware.vulkan.version", 0x00401000)
    }
    private var details by mutableStateOf(false)
    private var viewerRequest by mutableIntStateOf(0)
    private var deferredIntentUri by mutableStateOf<Uri?>(null)
    private var markupPresented: (() -> Unit)? = null
    private var markupRefreshPending: DrawingSaveResult? = null
    private var quietReload by mutableStateOf(false)
    private var viewportUri: Uri? = null
    private val viewportPrefs by lazy { getSharedPreferences("drawing-viewports", MODE_PRIVATE) }
    private var busy by mutableStateOf(false)
    private var drawing: DrawingView? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val verifier = Executors.newSingleThreadExecutor()
    private var modelScale by mutableDoubleStateOf(1.0)
    private var drawingUnit by mutableIntStateOf(0)
    private var scene: RenderScene? by mutableStateOf(null)
    private var snapIndex: SnapIndex? = null
        set(value) {
            field = value
            if (value != null) lifecycleScope.launch(Dispatchers.Default) {
                value.refineDenseCells()
            }
        }
    private val markupCatalog = MarkupCatalog()
    private var currentOriginal: File? = null
        set(value) {
            markupCatalog.clear()
            field = value
        }
    private var saving by mutableStateOf(false)
    private var recentFiles by mutableStateOf(emptyList<LocalDrawing>())
    private val recentDrawings by lazy { RecentDrawings(File(filesDir, "recent-drawings")) }
    private var savedFiles by mutableStateOf(emptyList<LocalDrawing>())
    private var localMessage by mutableStateOf("")
    private val localDrawings by lazy { LocalDrawings(File(filesDir, "drawings")) }
    private var session by mutableStateOf(DrawingSession())
    private val draftBinding get() = session.binding
    private var lastUri: Uri? = null
    private val tabManager by lazy { DrawingTabManager(applicationContext) }

    private val tabs get() = session.tabs
    private data class Incoming(val uri: Uri, val name: String?, val refresh: Boolean,
                                val accepted: () -> Unit, val cancelled: () -> Unit)
    private var choice by mutableStateOf<Incoming?>(null)
    private val openingTab get() = session.openingTab
    private val switchingTo get() = session.switchingTo


    private fun requestDrawing(uri: Uri, name: String? = null, refresh: Boolean = false,
                               accepted: () -> Unit = {}, cancelled: () -> Unit = {}) {
        if (busy || saving || choice != null) { cancelled(); return }
        val key = tabManager.documentKey(uri)
        val existing = session.existing(key, uri.toString())
        when {
            existing != null -> {
                // An explicit reopen can carry a new provider grant or a
                // cloud refresh request, even when this tab is already active.
                if (refresh || uri.scheme == "content")
                    startDocument(uri, name ?: existing.name, refresh, existingTab = existing.key)
                else activateTab(existing.key)
                accepted()
            }
            tabs.current == null -> {
                startDocument(uri, name, refresh)
                accepted()
            }
            else -> choice = Incoming(uri, name, refresh, accepted, cancelled)
        }
    }

    private fun startDocument(uri: Uri, name: String?, refresh: Boolean, replace: String? = null,
                              existingTab: String? = null) {
        val displayed = lastUri?.takeIf { scene != null && !rendererFailed }?.let(tabManager::documentKey)
        session = session.opening(existingTab, replace, displayed)
        // Retain the launch URI across recreation when no prior document exists.
        if (scene == null && tabs.current == null) lastUri = uri
        open(uri, false, name, refreshCloud = refresh)
    }

    private fun activateTab(key: String) {
        if (busy || saving || choice != null) return
        val tab = tabs.items.firstOrNull { it.key == key } ?: return
        if (key == tabs.active && scene != null && !rendererFailed) {
            viewerRequest++
            return
        }
        startDocument(Uri.parse(tab.source),tab.name,false,existingTab=key)
    }

    private fun dismissTab(key: String) {
        if (busy || saving || choice != null) return
        val selected = key == tabs.active
        session = session.close(key)
        layerViews.remove(key)
        drawing?.releaseInactiveTab()
        tabManager.retain(tabs)
        if (!selected) return
        val next = tabs.current
        if (next == null) closeDrawing()
        else startDocument(Uri.parse(next.source),next.name,false,existingTab=next.key)
    }

    private fun closeFailedDrawing() {
        if (!rendererFailed || busy || saving) return
        // Before the first frame, active still belongs to the previous drawing.
        // A new document has no tab yet. Restored documents can match by URI.
        val previous = session.recoveryTab
        val failed = if (openingTab) {
            switchingTo ?: lastUri?.let { session.existing(tabManager.documentKey(it), it.toString())?.key }
        } else tabs.active
        if (failed != null && failed != previous?.key) session = session.close(failed)

        // Clear the failed scene and its draft binding before resolving the next
        // source. A failed recovery must not reactivate the discarded frame.
        closeDrawing(keepTabs = tabs.items.isNotEmpty())
        val next = previous ?: tabs.current ?: return
        startDocument(Uri.parse(next.source), next.name, refresh = false, existingTab = next.key)
    }

    private fun documentReady() {
        val target = lastUri ?: return
        val source = currentOriginal?.let(Uri::fromFile) ?: target
        val tab = DocumentTab(tabManager.documentKey(target), source.toString(), filename)
        markupRefreshPending = null
        session = session.presented(tab, quietReload)
        tabManager.retain(tabs)
    }
    private val drawingOrigins by lazy { getSharedPreferences("drawing-origins", MODE_PRIVATE) }
    private val requests = DrawingRequests()
    private val serial get() = requests.serial
    private var started = 0L
    private var lastReport = JSONObject()
    private fun usesIndexedWriter() =
        lastReport.optBoolean("blockView") || lastReport.optBoolean("indexedEdit")
    // The displayed scene has a coordinate frame even without a writable original.
    private val modelFrame: String
        get() = "${lastReport.optDouble("modelOriginX")}:${lastReport.optDouble("modelOriginY")}:$modelScale"
    private var drawingLayers by mutableStateOf(emptyList<DwgLayer>())
    private var layerVisibility by mutableStateOf(LayerVisibility())
    private val layerViews = mutableMapOf<String, LayerView>()
    private var displayedRamSource by mutableStateOf<DrawingOpenCoordinator.RamRetry?>(null)
    private val layerScenes by lazy { LayerScenes(applicationContext) }

    private fun changeLayers(next: LayerVisibility) {
        val target = lastUri ?: return
        if (busy || saving || scene == null) return
        val key = tabManager.documentKey(target)
        if (next.overrides == layerVisibility.overrides) {
            layerVisibility = next
            layerViews[key] = (layerViews[key] ?: LayerView()).copy(visibility = next)
            return
        }
        // Reuse the verified local original and camera. No writer or Cloud refresh is involved.
        val frame = draftBinding?.frame ?: modelFrame
        val selection = LayerView(next, next.specification(frame), layerViews[key]?.revision)
        val requestId = serial
        quietReload = true
        busy = true
        layerScenes.select(next) { prepared ->
            if (requestId != serial || isDestroyed) return@select
            busy = false
            if (prepared == null) {
                open(if (displayedRamSource != null) target else currentOriginal?.let(Uri::fromFile) ?: target,
                    false, filename, quiet = true,
                    ramRetry = displayedRamSource, layerRequest = selection)
                return@select
            }
            // Keep the previous scene and snap index together until the replacement is ready.
            scene = prepared.data
            displayedReport = prepared.layerReport ?: lastReport
            snapIndex = prepared.snaps
            drawing?.snapIndex = prepared.snaps
            tabManager.present(currentOriginal, target, layerCacheKey("view-$requestId", selection.specification))
            drawing?.layerScene(prepared)
            layerVisibility = next
            layerViews[key] = selection
        }
    }
    private var displayedReport by mutableStateOf(lastReport)
    private val accuracy by derivedStateOf { DrawingAccuracy.read(displayedReport) }
    private val main = Handler(Looper.getMainLooper())
    private val picker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
            if (u != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                requestDrawing(u)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Pending choices are not restored with tabs. Accepted requests have already cleared choice.
        lifecycle.cancelPendingDrawing {
            val pending = choice
            choice = null
            pending?.cancelled()
        }
        AppLanguage.initialize(applicationContext)
        AnonymousDwg.initialize(applicationContext)
        if (!supportsVulkan) {
            android.app.AlertDialog.Builder(this)
                .setTitle("OpenCadCloud · Vulkan 1.1+")
                .setMessage(ui("Çizimleri görüntülemek için cihazın Vulkan 1.1 veya üstünü desteklemesi gerekiyor."))
                .setPositiveButton(ui("Kapat")) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            expireSharedAttachments(cacheDir)
            DrawingPhotoScratch.expire(cacheDir)
            DrawingDownloadScratch.expire(cacheDir)
        }
        DrawingSync.schedule(applicationContext)
        PhotoReconnect.start(applicationContext)
        lifecycleScope.launch {
            CloudSessionStore.changes.collectLatest { generation ->
                val prior = savedRamShare?.takeIf { it.displayed.generation != generation }
                if (prior != null) savedRamShare = null
                ModelPackets.clear()
                drawing?.releaseInactiveTab()
                recentFiles = emptyList()
                val access = withContext(Dispatchers.IO) { documentAccess.snapshot() }
                val selected = lastUri
                val bound = draftBinding?.uri?.let(Uri::parse)
                if ((selected != null && !access(selected)) || (bound != null && !access(bound))) {
                    busy = false
                    saving = false
                    markupPresented = null
                    markupRefreshPending = null
                    details = false
                    closeDrawing()
                }
                choice?.takeUnless { access(it.uri) }?.let {
                    choice = null
                    it.cancelled()
                }
                session = session.copy(tabs = tabs.filterSources { access(Uri.parse(it)) })
                tabManager.retain(tabs)
                refreshLocalFiles(prior, generation)
            }
        }
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            // A second attachment can arrive while decoding or saving the first.
            // Leave lastUri bound to the current document until the handoff.
            LaunchedEffect(deferredIntentUri, busy, saving, choice, openingTab) {
                if (!busy && !saving && !openingTab && choice == null) deferredIntentUri?.let {
                    deferredIntentUri = null
                    openIntentUri(it)
                }
            }
            LaunchedEffect(busy, openingTab) {
                if (!busy && openingTab && !rendererFailed) {
                    val previous = session.recoveryTab
                    session = session.finishOpening()
                    val failure = status
                    if (previous == null) {
                        closeDrawing(keepTabs = true)
                        status = failure
                        localMessage = failure
                    } else {
                        android.widget.Toast.makeText(this@MainActivity, uiMessage(failure), android.widget.Toast.LENGTH_LONG).show()
                        // A resolution refusal leaves the original scene and URI intact.
                        if (scene == null || lastUri?.let(tabManager::documentKey) != previous.key) {
                            session = session.opening(previous.key, null)
                            open(Uri.parse(previous.source), false, previous.name)
                        }
                    }
                }
            }
            var theme by remember {
                val saved = preferences.getString("drawingTheme", null)
                val fallback = if (preferences.getBoolean("light", true)) DrawingTheme.MIXED else DrawingTheme.DARK
                mutableStateOf(DrawingTheme.entries.firstOrNull { it.name == saved } ?: fallback)
            }
            DrawingWindowTheme(window, theme.lightUi) {
                LocalizedUi { AdaptiveAppLayout {
                    PocketUi(
                        filename,
                        status,
                        busy,
                        openingKey = if (busy && !quietReload) viewportUri?.let(tabManager::documentKey) else null,
                        controls = ViewerControls(
                            quietReload = quietReload,
                            switchingTab = busy && switchingTo != null,
                            viewerRequest = viewerRequest,
                            tabs = session.displayedTabs,
                            onSelectTab = ::activateTab,
                            onCloseTab = ::dismissTab,
                            modelScale = modelScale,
                            modelFrame = modelFrame,
                            unitCode = drawingUnit,
                            createView = { createDrawingView(theme.lightCanvas) },
                        ),
                        loaded = scene != null,
                        draftBinding = draftBinding,
                        ramPinBinding = ramBinding(),
                        savedRamBinding = ramShare?.binding,
                        ramLocalCopy = displayedRamSource?.let { it.copy != null || it.target.scheme == "file" } == true,
                        recentFiles = recentFiles,
                        accuracy = accuracy,
                        onRefreshLibrary = ::refreshLocalFiles,
                        onClearRecent = {
                            val revision = CloudSessionStore.changes.value
                            worker.execute {
                                runCatching {
                                    val access = documentAccess.snapshot()
                                    if (revision == CloudSessionStore.changes.value)
                                        recentDrawings.clearHistory { access(Uri.fromFile(it)) }
                                }
                                    .onSuccess { main.post {
                                        if (revision == CloudSessionStore.changes.value) recentFiles = emptyList()
                                    } }
                                    .onFailure {
                                        main.post { localMessage = "Geçmiş temizlenemedi." }
                                    }
                            }
                        },
                        savedFiles = savedFiles,
                        saving = saving,
                        localMessage = localMessage,
                        onMessageConsumed = { localMessage = "" },
                        onFileInfo = { done ->
                            val original = currentOriginal
                            val name = filename
                            val uri =
                                lastUri?.let {
                                    drawingOrigins.getString(it.toString(), null)?.let(Uri::parse)
                                        ?: it
                                }
                            worker.execute {
                                val result = runCatching {
                                    check(original != null && uri != null) {
                                        "Önce bir dosya açın."
                                    }
                                    val signature =
                                        original.inputStream().use {
                                            String(
                                                ByteArray(6).also { bytes ->
                                                    check(it.read(bytes) == 6)
                                                },
                                                Charsets.US_ASCII,
                                            )
                                        }
                                    listOf(
                                        "Dosya adı" to name,
                                        "Konum" to uri.toString(),
                                        "Dosya türü" to "DWG",
                                        "DWG sürümü" to dwgVersion(signature),
                                        "Boyut" to
                                            android.text.format.Formatter.formatFileSize(
                                                this@MainActivity,
                                                original.length(),
                                            ),
                                    ) + DrawingSync(applicationContext).details(uri)
                                }
                                main.post { done(result) }
                            }
                        },
                        onSaveLocal = { saveLocal() },
                        layers = drawingLayers,
                        visibility = layerVisibility,
                        onLayers = ::changeLayers,
                        onLayerPanelOpen = { layerScenes.panelOpened() },
                        onLayerPreview = { next ->
                            if (next.overrides != layerVisibility.overrides) {
                                layerScenes.preview(next, drawing)
                            }
                        },
                        onCloudDestination = { generation, done ->
                            // Read the committed binding here. Compose can still show the pre-save revision.
                            val expected = cloudBinding?.let { DisplayedShare(it, generation) }
                            val uri = cloudUri
                            if (uri == null || expected == null || !canPresentShare(expected) || saving) {
                                done(Result.failure(IllegalStateException("Çizimi yeniden açın.")))
                            } else worker.execute {
                                val result = runCatching {
                                    check(expected.current()) { "Oturum değişti." }
                                    val target = drawingOrigins.getString(uri.toString(), null)?.let(Uri::parse) ?: uri
                                    UploadChoice(expected, target, DrawingSync(applicationContext).destination(target))
                                }
                                main.post {
                                    if (!isDestroyed) done(result.mapCatching { choice ->
                                        check(choice.matches(cloudBinding, cloudUri) && canPresentShare(expected) && !saving) {
                                            "Dosya değişmiş. Yeniden açın."
                                        }
                                        choice
                                    })
                                }
                            }
                        },
                        onQueueCloud = { choice, destination, done ->
                            val name = filename
                            val source = cloudFile
                            val expected = choice.expected
                            if (source != null && !saving && canPresentShare(expected) && choice.matches(cloudBinding, cloudUri))
                                worker.execute {
                                    val result = runCatching {
                                        val origin = drawingOrigins.getString(expected.binding.uri, null) ?: expected.binding.uri
                                        check(origin == choice.target.toString()) { "Dosya değişmiş. Yeniden açın." }
                                        DrawingSync(applicationContext)
                                            .enqueue(choice.target, name, source, destination, expected = expected)
                                    }
                                    main.post {
                                        if (!isDestroyed) {
                                            if (choice.matches(cloudBinding, cloudUri)) localMessage =
                                                result.exceptionOrNull()?.message ?: "Buluta yükleme sıraya alındı."
                                            done(result)
                                        }
                                    }
                                }
                            else done(Result.failure(IllegalStateException("Dosya değişmiş. Yeniden açın.")))
                        },
                        onCoordinateList = { done ->
                            val source = draftBinding
                            if (source == null) done(Result.failure(IllegalStateException(ui("Çizim açılamadı"))))
                            else listCatalog(drawings = true, tables = true, parse = { json, _, _, _ ->
                                coordinateCatalog(json.readText(), source)
                            }, done = done)
                        },
                        onPenList = { source, erased, done ->
                            val hidden = drawingLayers.filterNot(layerVisibility::visible).map { it.id }.toSet()
                            val handles = scene?.penHandles
                            if (source != draftBinding) done(Result.failure(IllegalStateException("Çizim değişti.")))
                            else if (erased.isEmpty() && (handles == null || handles.length() == 0))
                                done(Result.success(PenCatalog(emptyList())))
                            else listCatalog(drawings = true, pens = true, parse = { json, x, y, scale ->
                                val visible = if (handles == null) emptySet() else
                                    (0 until handles.length()).map { handles.getLong(it) }.toSet()
                                penCatalog(json.readText(), visible, x, y, scale, hidden, erased)
                            }, done = done)
                        },
                        onPenSave = { source, edits, saved, done ->
                            val writes = runCatching {
                                require(source == draftBinding)
                                edits.writes(source, saved)
                            }.getOrNull()
                            if (writes.isNullOrEmpty()) done(ui("Kalem çizimi doğrulanamadı."))
                            else persistMarkup(writes.first().rect, writes.first().note, writes.first().color,
                                0, false, done, drawing = true, batch = writes)
                        },
                        onCoordinateSave = { table, done ->
                            val payload = runCatching { table.payload(requireNotNull(draftBinding)) }.getOrNull()
                            if (payload == null) done(ui("Çizim koordinat bilgisi geçersiz."))
                            else persistMarkup(doubleArrayOf(0.0,0.0,1.0,1.0), payload, 7, table.handle, table.delete, done, drawing = true)
                        },
                        onDraftSave = ::saveDraft,
                        onDraftList = { done -> listDrafts(done) },
                        clearSceneCache = {
                            if (!busy && !saving) withContext(worker.asCoroutineDispatcher()) {
                                cacheManager.clearGenerated()
                            }
                        },
                        onMarkupBatchSave = { drafts, done ->
                            val mtext = drafts.firstOrNull()?.mtext == true
                            val groups = drafts.mapNotNull { draft ->
                                if (draft.mtext != mtext) null
                                else if (mtext) {
                                    runCatching {
                                        draft.drawingWrites(
                                            lastReport.optDouble("modelOriginX", Double.NaN),
                                            lastReport.optDouble("modelOriginY", Double.NaN),
                                            modelScale,
                                        )
                                    }.getOrNull()
                                } else markupRect(draft.start, draft.end)?.let {
                                    listOf(MarkupWrite(it, draft.note, draft.color))
                                }
                            }
                            val writes = groups.flatten()
                            if (writes.isEmpty() || groups.size != drafts.size)
                                done("Çizimi yeniden açıp tekrar deneyin.")
                            else
                                persistMarkup(
                                    writes[0].rect,
                                    writes[0].note,
                                    writes[0].color,
                                    0,
                                    false,
                                    done,
                                    batch = writes,
                                    drawing = mtext,
                                    submittedDrafts = drafts,
                                )
                        },
                        onMarkupClose = { closed ->
                            val pending = markupRefreshPending
                            if (pending != null && !saving && !busy && lastUri == pending.target &&
                                draftBinding?.revision == pending.hash) {
                                markupRefreshPending = null
                                markupPresented = closed
                                open(pending.target, false, filename, quiet = true, saved = pending)
                            } else closed()
                        },
                        onMarkupList = { done -> listMarkups(done) },
                        onMarkupChange = { entry, a, b, note, color, delete, done ->
                            val rect =
                                if (a != null && b != null) markupRect(a, b)
                                else entry.rect.toDoubleArray()
                            if (rect == null) done("Çizimi yeniden açın.")
                            else
                                persistMarkup(
                                    rect,
                                    note,
                                    color,
                                    entry.handle.toLong(16),
                                    delete,
                                    done,
                                    savedText = entry.mtext,
                                )
                        },
                        onShareLocal = { shareLocal() },
                        onShareLink = { shareLink() },
                        onPinShortcut = { pinShortcut() },
                        onPinOpen = { uri, name, accept, cancel ->
                            requestDrawing(uri, name, accepted=accept, cancelled=cancel)
                        },
                        onLocalOpen = { f ->
                            requestDrawing(Uri.fromFile(f.file), f.name, true)
                        },
                        theme = theme,
                        onTheme = { next ->
                            if (next.lightCanvas != theme.lightCanvas) drawing?.setLight(next.lightCanvas)
                            theme = next
                            preferences.edit().putString("drawingTheme", next.name).remove("light").apply()
                        },
                        onDocumentOpen = { uri, name ->
                            requestDrawing(uri, name)
                        },
                        onOpen = {
                            // Some Android providers identify DWG files only as binary data.
                            picker.launch(arrayOf(
                                "image/vnd.dwg", "image/dwg", "image/x-dwg", "drawing/dwg",
                                "application/acad", "application/x-acad", "application/x-dwg",
                                "application/dwg", "application/autocad", "application/x-autocad",
                                "application/vnd.dwg", "application/vnd.autocad",
                                "application/x-autocad-dwg", "application/octet-stream",
                            ))
                        },
                        onReport = { details = true },
                        onCloudOpen = { file, name ->
                            requestDrawing(file, name, true)
                        },
                    )
                    choice?.let { request ->
                        val format = rememberDrawingTimeFormat()
                        val current = tabs.current?.let { documentLabel(it.key, it.name, format) }
                        val next = request.name ?: request.uri.lastPathSegment?.substringAfterLast('/')
                            ?.takeIf { it.endsWith(".dwg", true) }
                        DocumentChoice(current.orEmpty(), next?.let { documentLabel(tabManager.documentKey(request.uri), it, format) }) { keep ->
                            choice = null
                            if (keep == null || busy || saving) request.cancelled()
                            else {
                                startDocument(request.uri,request.name,request.refresh,if (keep) null else tabs.active)
                                request.accepted()
                            }
                        }
                    }
                    if (rendererFailed) {
                        RendererFailureDialog(
                            canClose = !busy && !saving,
                            onRetry = { drawing?.retry() },
                            onClose = ::closeFailedDrawing,
                        )
                    }
                    if (details) {
                        val reportText = if (BuildConfig.PRODUCTION) null else {
                            // Pretty-print only when opened, after the first frame metrics arrive.
                            val original = remember(displayedReport, busy) { displayedReport.toString(2) }
                            val text by produceState(original, displayedReport, busy) {
                                val current = snapIndex
                                value = original
                                if (!busy && current != null && displayedReport === lastReport) {
                                    val checksum = withContext(Dispatchers.Default) { current.decodedSnapChecksum() }
                                    if (checksum != null) value = JSONObject(original)
                                        .put("decodedSnapChecksum", checksum).toString(2)
                                }
                            }
                            text
                        }
                        val shareReport: (() -> Unit)? = if (reportText == null) null else {
                            val reportName = (draftBinding ?: ramBinding())?.let {
                                documentLabel(it.uri, filename, rememberDrawingTimeFormat())
                            } ?: filename
                            val share: () -> Unit = {
                                startActivity(drawingReportChooser(reportName, reportText))
                            }
                            share
                        }
                        DrawingReportDialog(
                            accuracy = accuracy,
                            status = status,
                            reportText = reportText,
                            canDecode = !busy && !saving && lastUri != null,
                            onShare = shareReport,
                            onDecode = {
                                details = false
                                if (!saving && !busy) lastUri?.let { open(it, true) }
                            },
                            onDismiss = { details = false },
                        )
                    }
                }
            }
        }
        }
        // A recreated task resumes its current document, never the stale launch attachment.
        if (savedInstanceState?.containsKey("documentUri") == true) {
            val restored = DocumentTabs.restore(savedInstanceState.getString("documentTabs"))
            val target = savedInstanceState.getString("documentUri")?.let(Uri::parse)
            val generation = serial
            val token = savedInstanceState.getString("saveToken")
            val pending = saveResume.find(token, restored)
            if (token != null) {
                saveToken = token
                restoringTabs = restored
                busy = true
                filename = "DWG"
                status = "Kaydediliyor…"
            }
            lifecycleScope.launch {
                val outcome = pending?.outcome?.await()
                val account = CloudSessionStore.changes.value
                val (visibleTabs, resumeUri, saved) = withContext(Dispatchers.IO) {
                    val access = documentAccess.snapshot()
                    val visible = restored.filterSources { access(Uri.parse(it)) }
                    val tab = restored.current
                    val saved = if (token != null && pending == null && tab != null &&
                        visible.current == tab && target?.toString() == tab.source) {
                        IndexedSaveReceipt.restore(applicationContext, token, tab.source, access)
                    } else outcome?.getOrNull()
                    val resume = if (saved == null) target?.takeIf(access)
                        else saved.target.takeIf {
                            visible.current == restored.current && access(it) && access(saved.resumeUri)
                        }
                    Triple(visible, resume, saved)
                }
                if (generation != serial) return@launch
                if (token != null) {
                    restoringTabs = null
                    saveToken = null
                    busy = false
                    refreshLocalFiles()
                }
                if (account != CloudSessionStore.changes.value) return@launch
                session = DrawingSession(tabs = visibleTabs)
                resumeUri?.let { uri ->
                    if (saved == null) {
                        startDocument(uri, tabs.current?.name, false)
                        outcome?.exceptionOrNull()?.let { localMessage = it.message ?: ui("İşlem tamamlanamadı.") }
                    } else {
                        val previous = checkNotNull(restored.current)
                        val tab = DocumentTab(tabManager.documentKey(uri), saved.resumeUri.toString(), previous.name)
                        session = session.committed(tab, null)
                        if (saved.indexedCopy && tab.key != previous.key) {
                            viewportPrefs.getString(previous.key, null)?.let { view ->
                                viewportPrefs.edit().putString(tab.key, view).apply()
                            }
                        }
                        // Recreation has no previous frame to keep on screen.
                        open(uri, false, tab.name, saved = saved)
                        localMessage = saved.message
                    }
                }
            }
        } else {
            intent?.let(::openIncomingDrawing)
        }
    }

    private fun createDrawingView(light: Boolean): DrawingView =
        DrawingView(
                this,
                { _ ->
                    android.util.Log.e("OpenCadCloudRenderer", "Vulkan failure")
                    rendererFailed = true
                    busy = false
                    finishOpen()
                },
                { rendered ->
                    if (rendered !== scene) return@DrawingView
                    rendererFailed = false
                    if (lastReport.optBoolean("preview", false) || !requests.consumeFrame()) return@DrawingView
                    val frameReceived = if (BuildConfig.PRODUCTION) 0L else SystemClock.elapsedRealtime()
                    documentReady()
                    layerScenes.warm()
                    busy = false
                    if (!quietReload) viewerRequest++
                    finishOpen()
                    status = "Çizim hazır"
                    if (!BuildConfig.PRODUCTION) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        lastReport.put("firstFrameTotalMs", elapsed)
                        lastReport.put("readyCallbackMs", started + elapsed - frameReceived)
                        if (BuildConfig.DEBUG && BuildConfig.READER_BENCH) {
                            val fields = arrayOf("dwgReader", "cacheHit", "segments", "sourceBytes", "nativeCallWallMs",
                                "copyHashMs", "firstFrameTotalMs", "geometryMs", "planMs", "decodeMs")
                            android.util.Log.i("OccBench", JSONObject(lastReport, fields).toString())
                        }
                        android.util.Log.i("OpenCadCloudBench", lastReport.toString())
                    }
                },
            )
            .also {
                drawing = it
                if (busy && scene == null) it.prepareDevice()
                it.setLight(light)
                it.snapIndex = snapIndex
                if (scene != null) it.lineweights = lastReport.optBoolean("lineweightDisplay", true)
                scene?.let(it::scene)
            }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberViewport()
        // An explicit null records a closed drawing and prevents reopening the launch URI.
        // One-shot attachment grants can expire with the process. The verified internal copy
        // remains readable; drawingOrigins still resolves its original save destination.
        val resumeUri = currentOriginal?.takeIf { it.isFile }?.let(Uri::fromFile) ?: lastUri
        val snapshot = restoringTabs ?: tabs
        outState.putString("documentUri", snapshot.current?.source ?: resumeUri?.toString())
        outState.putString("documentTabs", snapshot.encode())
        outState.putString("saveToken", saveToken)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!supportsVulkan) return
        setIntent(intent)
        openIncomingDrawing(intent)
    }

    private fun openIncomingDrawing(intent: Intent) {
        intent.incomingDrawingUri()?.let(::openIntentUri)
    }

    private fun openIntentUri(uri: Uri) {
        if (busy || saving || openingTab || choice != null) {
            deferredIntentUri = uri
            return
        }
        deferredIntentUri = null
        if (uri.scheme == "opencadcloud" && uri.host == "drawing") {
            val target = DrawingShortcuts(this).resolve(uri)
            if (target == null) {
                localMessage =
                    "Kısayolun dosyası bulunamadı. Dosyayı yeniden seçip kısayol oluşturun."
                return
            }
            requestDrawing(target.first, target.second)
        } else {
            requestDrawing(uri)
        }
    }

    private fun ramBinding() = if (draftBinding == null && scene?.volatileStorage == true)
        displayedRamSource?.pinBinding(lastUri, modelFrame) else null

    private var savedRamShare by mutableStateOf<SavedRamShare?>(null)
    private val ramShare get() = savedRamShare?.takeIf { it.matches(ramBinding()) }
    // Prefer an existing local destination. Only a provider-only RAM tab
    // needs its newly saved My Files copy for local actions.
    private val providerCopy get() = ramShare?.takeIf {
        displayedRamSource?.let { retry -> retry.copy == null && retry.target.scheme == "content" } == true
    }
    private val cloudBinding get() = draftBinding ?: ramShare?.binding
    private val cloudUri get() = ramShare?.uri ?: lastUri
    private val cloudFile get() = ramShare?.file ?: currentOriginal

    private fun canPresentLocal(expected: DisplayedShare) =
        !isFinishing && !isDestroyed && !busy && scene != null && expected.current() &&
            expected.binding == (draftBinding ?: ramBinding())

    private fun pinShortcut() {
        if (busy || saving || scene == null) return
        val shortcuts = DrawingShortcuts(this)
        if (!shortcuts.supported()) {
            localMessage = "Telefonun ana ekran uygulaması kısayol eklemeyi desteklemiyor."
            return
        }
        val source = currentOriginal
        val retry = displayedRamSource
        val saved = providerCopy
        val expected = DisplayedShare(draftBinding ?: ramBinding() ?: return, CloudSessionStore.changes.value)
        val name = filename
        val external = lastUri
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val target =
                    if (source == null)
                        Uri.fromFile(openCoordinator.durableFile(checkNotNull(retry), expected, saved, documentAccess.snapshot()))
                    else if (external != null && android.provider.DocumentsContract.isTreeUri(external))
                        external
                    else {
                        // Retain the exact snapshot bound to this document, even after saving
                        // a new revision. Equal bytes do not imply a shared destination.
                        check(source.isFile)
                        Uri.fromFile(source)
                    }
                val label = expected.label(applicationContext, name)
                main.post {
                    try {
                        if (!canPresentLocal(expected)) return@post
                        localMessage =
                            if (shortcuts.request(target, name, label))
                                "Ana ekrana ekleme isteği gönderildi. Telefonun onayını tamamlayın."
                            else "Kısayol ekleme isteği kabul edilmedi."
                    } catch (e: Exception) {
                        localMessage = "Kısayol oluşturulamadı."
                    } finally {
                        saving = false
                    }
                }
            } catch (e: Exception) {
                main.post {
                    saving = false
                    localMessage = "Kısayol için dosya saklanamadı."
                }
            }
        }
    }

    private val documentAccess by lazy { DocumentAccess(applicationContext) }
    private val openCoordinator by lazy { DrawingOpenCoordinator(applicationContext, recentDrawings, localDrawings) }
    private val cacheManager by lazy { DrawingCacheManager(applicationContext) }

    private fun refreshLocalFiles(
        prior: SavedRamShare? = null,
        revision: Long = CloudSessionStore.changes.value,
    ) {
        worker.execute {
            val files = localDrawings.list()
            val access = documentAccess.snapshot()
            val restored = if (prior != null && CloudSessionStore(applicationContext).sessionRevision() != null)
                prior.afterLogin(revision, files, access) else null
            val recent = recentDrawings.list().filter { access(Uri.fromFile(it.file)) }
            main.post {
                if (revision != CloudSessionStore.changes.value || isDestroyed) return@post
                if (savedRamShare == null && restored?.matches(ramBinding()) == true) savedRamShare = restored
                savedFiles = files
                recentFiles = recent
            }
        }
    }

    private fun ramNotice() =
        ui("Depolama alanı yetersiz. Çizim bellekte açıldı. Kalıcı kopya oluşturulmadı.")

    private fun rememberViewport(copyKey: String? = null) {
        if (scene?.volatileStorage == true) return
        val uri = viewportUri ?: return
        val view = drawing ?: return
        val t = view.viewportBeforeNote ?: view.transform
        if (scene == null || t.width <= 1 || t.height <= 1) return
        val value =
            DrawingViewport.capture(
                t,
                lastReport.optDouble("modelOriginX", Double.NaN),
                lastReport.optDouble("modelOriginY", Double.NaN),
                modelScale,
            ) ?: return
        val encoded = org.json.JSONArray(listOf(value.x, value.y, value.unitsPerZoom)).toString()
        val editor = viewportPrefs.edit().putString(tabManager.documentKey(uri), encoded)
        // An independent copy can reopen before the next Activity pause.
        if (copyKey != null) editor.putString(copyKey, encoded)
        editor.apply()
    }

    private fun closeDrawing(keepTabs: Boolean = false) {
        DrawingSync.activeUri = null
        DrawingSync.schedule(applicationContext)
        if (busy || saving) return
        rememberViewport()
        markupRefreshPending = null
        session = if (keepTabs) DrawingSession(tabs = tabs) else DrawingSession()
        layerScenes.reset()
        tabManager.clear()
        requests.cancel()
        releaseDecoder()
        drawing?.clear()
        scene = null
        snapIndex = null
        currentOriginal = null
        displayedRamSource = null
        lastUri = null
        filename = "OpenCadCloud · Motor testi"
        status = "DWG seçerek başlayın"
        metrics = ""
        rendererFailed = false
        lastReport = JSONObject()
        displayedReport = lastReport
        drawingLayers = emptyList()
        layerVisibility = LayerVisibility()
        if (!keepTabs) layerViews.clear()
        localMessage = ""
    }

    private fun saveDraft(command: DraftCommand, layerId: String?, done: (String?) -> Unit) {
        val edit = command.handle > 0 && (command.tool == DraftTool.LINE || command.tool == DraftTool.POLYLINE)
        if (edit && layerId != null && drawingLayers.any { it.id == layerId && !layerVisibility.visible(it) }) {
            done("Çizimi yeniden açın.")
            return
        }
        // A compact view above the edit limit also goes to the indexed writer.
        // The save coordinator checks the staged file before forwarding this ID.
        val visibleLayer = if (edit)
            layerVisibility.draftLayerOverride(layerId, drawingLayers) else 0L
        val x = lastReport.optDouble("modelOriginX", Double.NaN)
        val y = lastReport.optDouble("modelOriginY", Double.NaN)
        val payload =
            runCatching { command.payload(x, y, modelScale) }
                .getOrElse {
                    done("Geçerli noktalar seçin; çizimi yeniden açmanız gerekebilir.")
                    return
                }
        persistMarkup(
            doubleArrayOf(0.0, 0.0, 1.0, 1.0),
            payload,
            command.color,
            command.handle,
            command.delete,
            done,
            drawing = true,
            visibleLayer = visibleLayer,
        )
    }

    private fun markupRect(a: MeasurePoint, b: MeasurePoint): DoubleArray? {
        val originX = lastReport.optDouble("modelOriginX", Double.NaN)
        val originY = lastReport.optDouble("modelOriginY", Double.NaN)
        if (!originX.isFinite() || !originY.isFinite()) return null
        return doubleArrayOf(
            originX + minOf(a.x, b.x) * modelScale,
            originY + minOf(a.y, b.y) * modelScale,
            kotlin.math.abs(a.x - b.x) * modelScale,
            kotlin.math.abs(a.y - b.y) * modelScale,
        )
    }

    private fun persistMarkup(
        rect: DoubleArray,
        note: String,
        color: Int,
        handle: Long,
        delete: Boolean,
        done: (String?) -> Unit,
        drawing: Boolean = false,
        batch: List<MarkupWrite> = emptyList(),
        submittedDrafts: List<MarkupDraft> = emptyList(),
        savedText: Boolean = false,
        visibleLayer: Long = 0L,
    ) {
        if (busy || saving || scene == null) {
            done("Çizimin hazır olmasını bekleyin.")
            return
        }
        val source =
            currentOriginal
                ?: run {
                    done(if (scene?.volatileStorage == true) ramNotice() else "Önce bir DWG açın.")
                    return
                }
        val id = serial
        val saveBinding = draftBinding
        val name = filename
        val opened =
            lastUri
                ?: run {
                    done("Dosyanın kayıt konumu bulunamadı.")
                    return
                }
        val target =
            DrawingSaveOrigin.target(
                opened,
                drawingOrigins.getString(opened.toString(), null),
                source,
                cacheDir,
            )
        saving = true
        val request = DrawingSaveRequest(source, opened, target, name, rect, note, color, handle,
            delete, drawing, batch, saveBinding, submittedDrafts, savedText,
            indexedScene = usesIndexedWriter(), editBudget = CompactEditBudget.from(lastReport),
            visibleLayer = visibleLayer, priorMarkups = markupCatalog.snapshot(saveBinding))
        val transaction = DrawingSaveCoordinator.save(applicationContext, request)
        tabs.current?.let { tab ->
            val pending = DrawingSaveResume.Pending(tab, transaction, request.jobId.toString())
            saveResume.pending = pending
            saveToken = pending.token
        }
        transaction.whenComplete { result, problem ->
            lifecycleScope.launch {
                if (!isDestroyed && id == serial) {
                    if (problem != null) {
                        saveToken = null
                        saving = false
                        done(problem.message ?: "Kayıt doğrulanamadı. Orijinal dosya korundu.")
                    } else {
                        // An account switch can leave a local document accessible. Refresh
                        // that committed revision only after checking both destinations.
                        if (request.sessionGeneration != CloudSessionStore.changes.value) {
                            val generation = CloudSessionStore.changes.value
                            val allowed = withContext(Dispatchers.IO) {
                                runCatching {
                                    val access = documentAccess.snapshot()
                                    access(opened) && access(result.target)
                                }.getOrDefault(false)
                            }
                            if (isDestroyed || id != serial) return@launch
                            if (!allowed || generation != CloudSessionStore.changes.value) {
                                saveToken = null
                                saving = false
                                markupRefreshPending = null
                                details = false
                                closeDrawing()
                                refreshLocalFiles()
                                return@launch
                            }
                        }
                        saveToken = null
                        refreshLocalFiles()
                        val savedTab = DocumentTab(tabManager.documentKey(result.target),
                            result.resumeUri.toString(), name)
                        session = session.committed(savedTab,
                            saveBinding?.copy(uri = result.target.toString(), revision = result.hash))
                        // A verified app save keeps the active drawing's handles, including
                        // indexed copies published under a different local URI.
                        layerViews[savedTab.key] = LayerView(
                            layerVisibility, layerVisibility.specification(modelFrame), result.hash,
                        )
                        currentOriginal = result.source
                        lastUri = result.target
                        if (submittedDrafts.isNotEmpty()) {
                            markupRefreshPending = result
                            saving = false
                            done(null)
                        } else {
                            markupRefreshPending = null
                            markupPresented = {
                                saving = false
                                val generation = CloudSessionStore.changes.value
                                if (session.canContinueSave(result.target.toString(), result.hash,
                                        request.sessionGeneration, generation)) {
                                    done(null)
                                } else {
                                    // The durable commit already succeeded. A failed refresh must
                                    // not authorize an upload or share from a closed or stale tab.
                                    val reason = if (generation != request.sessionGeneration) ui("Oturum değişti.")
                                        else ui("Çizimi yeniden açın.")
                                    val notice = ui("DWG kaydedildi.") + " " + reason
                                    if (localMessage.isEmpty()) localMessage = notice
                                    done(notice)
                                }
                            }
                            open(result.target, false, name, quiet = true, saved = result)
                        }
                        if (result.message.isNotEmpty()) localMessage = result.message
                    }
                }
            }
        }
    }

    private fun listDrafts(done: (Result<List<DraftEntry>>) -> Unit) {
        listCatalog(drawings = true, parse = ::readDraftFile, done = done)
    }

    private fun listMarkups(done: (Result<List<MarkupEntry>>) -> Unit) {
        if (!busy && !saving && currentOriginal != null) {
            markupCatalog.get(draftBinding)?.let {
                if (!BuildConfig.PRODUCTION && BuildConfig.DEBUG &&
                    android.util.Log.isLoggable("OccCatalog", android.util.Log.DEBUG))
                    android.util.Log.d("OccCatalog", "cache hit")
                done(Result.success(it))
                return
            }
        }
        listCatalog(drawings = false, parse = { file, x, y, scale ->
            val json = file.readText()
            readMarkupCatalog(json, x, y, scale) to json
        }) { result ->
            done(result.map { (entries, json) ->
                markupCatalog.remember(draftBinding, entries, json)
                entries
            })
        }
    }

    private fun <T> listCatalog(
        drawings: Boolean,
        tables: Boolean = false,
        pens: Boolean = false,
        parse: (File, Double, Double, Double) -> T,
        done: (Result<T>) -> Unit,
    ) {
        val source = currentOriginal
        if (busy || saving || source == null) {
            done(Result.failure(IllegalStateException("Çizimin hazır olmasını bekleyin.")))
            return
        }
        val binding = draftBinding ?: run {
            done(Result.failure(IllegalStateException("Çizimi yeniden açın.")))
            return
        }
        val indexedScene = usesIndexedWriter()
        val generation = serial
        val trace = !BuildConfig.PRODUCTION && BuildConfig.DEBUG &&
            android.util.Log.isLoggable("OccCatalog", android.util.Log.DEBUG)
        val started = SystemClock.elapsedRealtime()
        val ox = lastReport.optDouble("modelOriginX", Double.NaN)
        val oy = lastReport.optDouble("modelOriginY", Double.NaN)
        val scale = modelScale
        if (drawings && (!ox.isFinite() || !oy.isFinite() || !scale.isFinite() || scale <= 0)) {
            done(Result.failure(IllegalStateException("Çizimi yeniden açın.")))
            return
        }
        saving = true
        // The activity handler and worker are shut down on destruction. A writer
        // completion must still release its private files after that point.
        val catalogMain = Handler(Looper.getMainLooper())
        val cleanup = Dispatchers.IO.asExecutor()
        worker.execute {
            val folder = File(noBackupFilesDir, "markup-jobs/" + java.util.UUID.randomUUID())
            try {
                check(folder.mkdirs()) { "Geçici klasör oluşturulamadı." }
                val hash = stageBoundDrawing(source, File(folder, "input.dwg"), binding)
                val staged = SystemClock.elapsedRealtime()
                val catalogKey = trustedPlan(applicationContext, hash)
                catalogMain.post {
                    if (isDestroyed || generation != serial) {
                        cleanup.execute { folder.deleteRecursively() }
                        return@post
                    }
                    val writer = MarkupWriter(applicationContext, catalogKey, indexedScene)
                    val callback: (String?) -> Unit = { problem ->
                        val listed = SystemClock.elapsedRealtime()
                        cleanup.execute {
                            val result = runCatching {
                                check(problem == null) { problem!! }
                                parse(File(folder, "markups.json"), ox, oy, scale)
                            }
                            folder.deleteRecursively()
                            main.post catalogResult@{
                                if (isDestroyed || generation != serial) return@catalogResult
                                saving = false
                                if (binding == draftBinding && source == currentOriginal) {
                                    if (!BuildConfig.PRODUCTION && trace) android.util.Log.d("OccCatalog",
                                        "drawing=$drawings ok=" + result.isSuccess +
                                            " copyMs=" + (staged - started) + " listMs=" + (listed - staged) +
                                            " totalMs=" + (SystemClock.elapsedRealtime() - started))
                                    done(result)
                                } else {
                                    done(Result.failure(IllegalStateException("Çizim değişti.")))
                                }
                            }
                        }
                    }
                    try {
                        if (pens) writer.pens(folder, callback)
                        else if (tables) writer.coordinates(folder, callback)
                        else if (drawings) writer.drawings(folder, callback) else writer.list(folder, callback)
                    } catch (e: Exception) {
                        callback(e.message ?: "Çizimi yeniden açın.")
                    }
                }
            } catch (e: Exception) {
                folder.deleteRecursively()
                main.post {
                    if (isDestroyed || generation != serial) return@post
                    saving = false
                    done(Result.failure(e))
                }
            }
        }
    }

    private fun saveLocal() {
        if (busy || saving || scene == null) return
        val source = currentOriginal
        val retry = displayedRamSource
        val expected = DisplayedShare(draftBinding ?: ramBinding() ?: return, CloudSessionStore.changes.value)
        val name = filename
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val offline = source == null && CloudSessionStore(applicationContext).sessionRevision() == null
                val saved = if (source != null) localDrawings.saveDisplayed(name, source, expected.binding,
                    providerFile = libraryDrawing(Uri.parse(expected.binding.uri)))
                    else openCoordinator.saveRam(name, checkNotNull(retry), expected)
                val files = localDrawings.list()
                main.post {
                    if (!canPresentLocal(expected)) return@post
                    if (source == null) savedRamShare = SavedRamShare.from(expected, saved.drawing, files, offline)
                    savedFiles = files
                    localMessage =
                        if (saved.added) "Dosyalarım’a kaydedildi."
                        else "Bu DWG zaten Dosyalarım’da kayıtlı."
                }
            } catch (e: Exception) {
                main.post { if (canPresentLocal(expected)) localMessage = e.message ?: "Dosya kaydedilemedi." }
            } finally {
                main.post { saving = false }
            }
        }
    }

    private fun canPresentShare(expected: DisplayedShare) =
        !isFinishing && !isDestroyed && !busy && scene != null &&
            expected.current() && cloudBinding == expected.binding

    private fun shareLink() {
        if (busy || saving || scene == null) return
        val source = cloudFile ?: return
        val opened = cloudUri ?: return
        val target = drawingOrigins.getString(opened.toString(), null)?.let(Uri::parse) ?: opened
        val expected = DisplayedShare(cloudBinding ?: return, CloudSessionStore.changes.value)
        val name = filename
        saving = true
        localMessage = "Paylaşım bağlantısı hazırlanıyor…"
        worker.execute {
            val result = runCatching {
                val label = expected.label(applicationContext, name)
                label to DrawingSync(applicationContext).shareLink(target, name, source, expected)
            }
            main.post {
                saving = false
                if (!canPresentShare(expected)) return@post
                result.fold(
                    { (label, link) ->
                        localMessage = ""
                        try {
                            startActivity(drawingLinkChooser(label, link))
                        } catch (_: Exception) {
                            localMessage = "Paylaşım penceresi açılamadı."
                        }
                    },
                    { error ->
                        localMessage = error.message ?: "Paylaşım bağlantısı oluşturulamadı."
                    },
                )
            }
        }
    }

    private fun shareLocal() {
        if (busy || saving || scene == null) return
        val original = currentOriginal
        val retry = displayedRamSource
        val saved = providerCopy
        val expected = DisplayedShare(draftBinding ?: ramBinding() ?: return, CloudSessionStore.changes.value)
        val name = filename
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val label = drawingShareLabel(expected.label(applicationContext, name))
                val uri = if (original != null) createDrawingShareSnapshot(label, original, expected)
                    else openCoordinator.shareRam(label, checkNotNull(retry), expected, saved)
                main.post {
                    try {
                        if (!canPresentLocal(expected)) return@post
                        startActivity(drawingFileChooser(label, uri))
                    } catch (e: Exception) {
                        localMessage = "Paylaşım açılamadı."
                    } finally {
                        saving = false
                    }
                }
            } catch (e: Exception) {
                main.post {
                    saving = false
                    if (canPresentLocal(expected)) localMessage = e.message ?: "Dosya paylaşılamadı."
                }
            }
        }
    }

    private fun open(uri: Uri, force: Boolean, sourceName: String? = null, quiet: Boolean = false,
                     ramRetry: DrawingOpenCoordinator.RamRetry? = null, refreshCloud: Boolean = false, fallback: File? = null,
                     layerRequest: LayerView? = null, saved: DrawingSaveResult? = null) {
        if (busy) return
        val request = requests.begin(uri.toString())
        layerScenes.reset()
        // Resolution can span frames. A save refresh must stay quiet from the first busy frame.
        quietReload = quiet
        // Keep the verified save destination notice while refreshing the same drawing.
        if (!quiet) localMessage = ""
        busy = true
        lifecycleScope.launch {
            val generation = CloudSessionStore.changes.value
            val tabSource = switchingTo?.let { key -> tabs.items.firstOrNull { it.key == key } }
                ?.let { Uri.parse(it.source) }
            val refreshDocument = !quiet && ramRetry == null && (tabSource != null || refreshCloud || force)
            val resolved = withContext(Dispatchers.IO) {
                runCatching { documentAccess.sourceForOpen(uri, tabSource, refreshDocument) }.getOrNull()
            }
            if (!requests.accepts(request)) return@launch
            busy = false
            if (generation != CloudSessionStore.changes.value) {
                open(uri, force, sourceName, quiet, ramRetry, refreshCloud, fallback, layerRequest, saved)
                return@launch
            }
            if (resolved == null) {
                status = ui("Dosya açılamadı")
                finishOpen()
                return@launch
            }
            val forceBenchDecode = !BuildConfig.PRODUCTION && BuildConfig.DEBUG && BuildConfig.READER_BENCH
            openResolved(resolved.uri, force || forceBenchDecode,
                sourceName, quiet, ramRetry, refreshCloud, resolved.fallback ?: fallback, layerRequest, saved)
        }
    }

    private fun openResolved(uri: Uri, force: Boolean, sourceName: String?, quiet: Boolean,
                             retry: DrawingOpenCoordinator.RamRetry?, refreshCloud: Boolean, fallback: File?,
                             layerRequest: LayerView?, saved: DrawingSaveResult?) {
        DrawingSaveCoordinator.pending?.let { transaction ->
            if (busy) return
            busy = true
            status = "Devam eden kayıt tamamlanıyor…"
            val waiting = serial
            transaction.whenComplete { _, _ -> main.post {
                if (!isDestroyed && waiting == serial) {
                    busy = false
                    open(uri, force, sourceName, quiet, retry, refreshCloud, fallback, layerRequest, saved)
                }
            } }
            return
        }
        val activeTarget = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
        // The view follows the tab. Keep the original grant for reads, saves and sync.
        val viewKey = tabManager.documentKey(uri)
        val remembered = layerViews[viewKey] ?: LayerView()
        fun selectionFor(hash: String) = layerRequest?.copy(revision = hash) ?: remembered.forRevision(hash)
        // A visibility change must never apply an older layer inventory to
        // different bytes or silently reset the active measurement frame.
        val layerBinding = draftBinding.takeIf { layerRequest != null }
        val requestedSpec = when {
            layerRequest == null -> remembered.specification
            layerRequest.specification.isEmpty() -> layerRequest.visibility.specification(modelFrame, keepFrame = true)
            else -> layerRequest.specification
        }
        // Reopening a tab must not repack an independently switchable layer.
        // A fallback requested by the visibility worker needs the exact subset.
        val ramRetry = retry != null
        val tryDefaultPacket = layerRequest == null && requestedSpec.isNotEmpty() && !force && !ramRetry
        if (busy) return
        if (layerRequest == null) lastUri = uri
        DrawingSync.activeUri = if (layerRequest != null) lastUri?.toString() else activeTarget
        rememberViewport(viewKey.takeIf { saved?.indexedCopy == true && saved.target == uri })
        val savedViewport =
            viewportPrefs
                .getString(viewKey, null)
                ?.let { runCatching { org.json.JSONArray(it) }.getOrNull() }
        viewportUri = uri
        val request = requests.begin(uri.toString())
        val id = request.serial
        started = SystemClock.elapsedRealtime()
        busy = true
        filename = sourceName ?: uri.lastPathSegment ?: "DWG"
        status = "Dosya hazırlanıyor…"
        metrics = ""
        rendererFailed = false
        if (!quiet) {
            details = false
            viewerRequest++
            val keepTab = session.keepPreviousFrame && !ramRetry && scene != null &&
                !rendererFailed && tabManager.displayed != null && tabManager.displayed?.file == currentOriginal
            if (keepTab) {
                tabManager.capture(drawing)
            }
            scene = null
            snapIndex = null
            session = session.copy(binding = null)
            currentOriginal = null
            displayedRamSource = null
            drawing?.clear(keepFrame = keepTab)
            if (!keepTab && !ramRetry) drawing?.prepareDevice()
        }
        var diagnosticVersion: String? = null
        fun decodeFailure(reason: String) {
            diagnosticVersion?.let { AnonymousDwg.failed(it, reason) }
        }
        val timedOut = Runnable {
            if (id == serial && busy) {
                decodeFailure("timeout")
                requests.cancel()
                releaseDecoder()
                busy = false
                finishOpen()
                status = "Motor yanıt vermedi veya bellek sınırına ulaştı. Daha küçük DWG deneyin."
            }
        }
        var retireDecode: ((Boolean) -> Unit)? = null
        val connection = DecodeConnection(this, { retireDecode?.invoke(it) }, lost = { reason ->
            if (id == serial && busy) decodeFailure("decoder")
            decoder = null
            main.removeCallbacks(timedOut)
            requests.cancel()
            busy = false
            status = if (session.awaitingSavedFrame) ui("Çizimi yeniden açın.") else reason
            finishOpen()
        })
        fun prepareDecoder() {
            main.post {
                if (id == serial && decoder == null) {
                    decoder = connection
                    connection.prepare()
                }
            }
        }
        var recovery = DrawingOpenCoordinator.RamRetry(uri, sourceName)
        fun retryStorage(cause: Throwable?, exhausted: Boolean = false): Boolean {
            if (ramRetry || id != serial) return false
            // Low free space alone cannot turn a corrupt file or a permission failure into a storage retry.
            if (!exhausted && cause?.isStorageFull() != true) return false
            main.removeCallbacks(timedOut)
            busy = false
            if (!BuildConfig.PRODUCTION) android.util.Log.i("OccRam", "retryAfterStorageFailure=true")
            open(recovery.target, force, recovery.name, quiet, ramRetry = recovery,
                fallback = fallback.takeIf { recovery.copy == null }, layerRequest = layerRequest, saved = saved)
            return true
        }
        val retainedSource = switchingTo?.takeIf { !force && !ramRetry && !refreshCloud && !quiet }
            ?.let { key -> tabs.items.firstOrNull { it.key == key } }
            ?.let { Uri.parse(it.source) }?.takeIf { it.scheme == "file" }?.path?.let(::File)
        fun publish(data: RenderScene, snaps: SnapIndex, json: JSONObject, original: File?,
                    saveTarget: Uri, originalHash: String, early: VulkanScene?, cached: Boolean,
                    sceneKey: String, ramCopy: File? = null, ramKey: String? = null) {
            val selection = selectionFor(originalHash)
            json.put("publishStartMs", SystemClock.elapsedRealtime() - started)
                val inventory = json.drawingLayers()
            val decodedVisibility = if (json.optString("layerSpec").isEmpty()) LayerVisibility()
                else selection.visibility
            json.remove("gpuMaterials")
            json.remove("gpuMasks")
            json.remove("layers")
            json.remove("layerSpec")
            main.post {
                if (!requests.accepts(request)) return@post
                busy = true
                val liveViewport =
                    if (quiet)
                        drawing?.transform?.let {
                            DrawingViewport.capture(
                                it,
                                lastReport.optDouble("modelOriginX"),
                                lastReport.optDouble("modelOriginY"),
                                modelScale,
                            )
                        }
                    else null
                modelScale = json.optDouble("modelScale", 1.0)
                drawingUnit = json.optInt("insunits", 0)
                if (!quiet && layerRequest == null) {
                    drawing?.lineweights = json.optBoolean("lineweightDisplay", true)
                }
                json.put("publishUiMs", SystemClock.elapsedRealtime() - started)
                requests.published(request)
                scene = data
                lastReport = json
                drawingLayers = inventory
                data.gpuLayers?.update(selection.visibility.hiddenIds(inventory))
                layerVisibility = selection.visibility
                layerViews[tabManager.documentKey(saveTarget)] = selection
                displayedReport = json
                status = "Görüntü ekrana yükleniyor…"

                metrics =
                    if (cached) "Önbellek · ${json.optInt("segments")} çizgi"
                    else
                        "DWG ${json.optLong("decodeMs")} ms · Hazırlık ${json.optLong("geometryMs")} ms · ${json.optInt("segments")} çizgi"
                val binding = if (original == null) null else DraftBinding(
                    saveTarget.toString(),
                    originalHash,
                    modelFrame,
                )
                session = session.copy(binding = binding)
                displayedRamSource = if (data.volatileStorage)
                    DrawingOpenCoordinator.RamRetry(saveTarget, filename, originalHash, ramCopy, ramKey) else null
                // A layer rebuild keeps the saved copy only for the same URI, revision, frame and account.
                savedRamShare = if (layerRequest != null && original == null)
                    savedRamShare?.takeIf { it.matches(displayedRamSource?.pinBinding(saveTarget, modelFrame)) }
                else null
                // A durable edit source does not create a disk-backed layer cache.
                layerScenes.attach(original.takeUnless { data.volatileStorage }, binding.takeUnless { data.volatileStorage },
                    inventory, decodedVisibility, json.optString("currentLayerId"),
                    RendererController.Prepared(data, snaps, early))
                currentOriginal = original
                if (original == null) localMessage = ramNotice()
                lastUri = saveTarget
                DrawingSync.activeUri = saveTarget.toString()
                snapIndex = snaps
                drawing?.snapIndex = snaps
                val restore =
                    liveViewport?.restore(
                        json.optDouble("modelOriginX"),
                        json.optDouble("modelOriginY"),
                        modelScale,
                    )
                        ?: savedViewport?.let { v ->
                            DrawingViewport(v.optDouble(0), v.optDouble(1), v.optDouble(2))
                                .restore(
                                    json.optDouble("modelOriginX"),
                                    json.optDouble("modelOriginY"),
                                    modelScale,
                                )
                        }
                rendererFailed = false
                val cover = tabManager.present(original.takeUnless { data.volatileStorage }, saveTarget, sceneKey)
                if (retainedSource != null && restore != null && drawing?.showTabFrame(cover, restore) == true) {
                    json.put("tabPreviewMs",SystemClock.elapsedRealtime()-started)
                }
                json.put("submitUiMs", SystemClock.elapsedRealtime() - started)
                drawing?.scene(data, true, restore, early, tabManager.displayed)
            }
        }
        main.postDelayed(timedOut, 330000)
        worker.execute {
            var lookup: SceneLookup? = null
            var owned: RamScene? = null
            var stagedInput: File? = null
            fun releaseInput() {
                // Only the private copy created for this request, never the source URI.
                stagedInput?.let { file ->
                    CadTextGlyphs.sidecar(file).delete()
                    file.delete()
                }
            }
            try {
                if (!refreshCloud || activeTarget != uri.toString()) {
                    DrawingSync.awaitPublication(Uri.parse(activeTarget))
                    if (!requests.accepts(request)) return@execute
                }
                if (retainedSource != null && uri.scheme == "file") {
                    val hot = tabManager.get(retainedSource, activeTarget)
                    if (hot != null && id == serial) {
                        val hotView = selectionFor(hot.revision)
                        val report = JSONObject(hot.report).put("memoryTab",true)
                        val hotSpec = report.optString("layerSpec")
                        if (hotSpec == hotView.specification || (tryDefaultPacket && hotSpec.isEmpty() &&
                            canReuseDefaultLayers(hotView.visibility, hot.scene.gpuLayers, report.drawingLayers()))) {
                            publish(hot.scene, hot.snaps, report, hot.original, Uri.parse(hot.target),
                                hot.revision, hot.packet, true, hot.sceneKey)
                            return@execute
                        }
                    }
                }
                if (refreshCloud) {
                    // Network and permission failures leave the last verified local DWG usable.
                    try {
                        DrawingSync(applicationContext).refreshForOpen(uri) { requests.accepts(request) }
                    } catch (_: Exception) {
                        // Continue with the verified local source when the refresh fails.
                    }
                    if (id != serial) return@execute
                }
                val readUri = if (retry == null) uri else {
                    check(uri == retry.target) { "Çizim değişti." }
                    openCoordinator.retryInput(retry, documentAccess.snapshot())
                }
                val source = openCoordinator.describe(readUri, sourceName, ramRetry)
                val name = source.name
                // Restored visibility can use the default packet after its dependencies are checked.
                val mayUseDefault = !ramRetry && (requestedSpec.isEmpty() || tryDefaultPacket)
                val hint = if (!mayUseDefault) null else SceneCache.candidateKey(
                    File(filesDir, "recent-drawings"), source.aliases, source.sizeHint,
                )?.let { SceneLookup.cacheKey(it, "") }
                if (id != serial) return@execute
                // Keep the existing disk reclamation policy for non-default layer selections.
                val protectedKey = hint.takeIf { requestedSpec.isEmpty() }
                val ram = if (cacheManager.needsRam(source.sizeHint, protectedKey, quiet, ramRetry)) RamScene() else null
                owned = ram
                val (root, noRecords) = cacheManager.workspace(id, ram, source.sizeHint)
                val candidate = if (force || ram != null || !mayUseDefault) null else hint
                    ?: SceneCache.candidateKey(
                        File(filesDir, "recent-drawings"), emptyList(), source.sizeHint, speculate = true,
                    )?.let { SceneLookup.cacheKey(it, "") }
                val packets = SceneLookup(root, verifier, candidate) { id == serial }
                lookup = packets
                val input = if (ram != null) File(root, "input-$id.dwg")
                    else File.createTempFile("input-", ".dwg", root).also { stagedInput = it }
                val ramSource = ram?.let { SceneInput(it::input) }
                // For a known miss, overlap process creation with the existing
                // bounded copy. Cache lookup and content checks still run.
                val largeOpen = source.sizeHint >= 8L * 1024 * 1024 && !quiet
                val warming = largeOpen && (force || noRecords)
                if (warming) prepareDecoder()
                val staged = openCoordinator.stage(readUri, fallback, input, source.sizeHint, ram, ramSource, retry, saved) { id == serial }
                if (layerBinding != null) {
                    check(layerBinding.uri == source.origin && layerBinding.revision == staged.hash) {
                        "Dosya değişmiş. Yeniden açın."
                    }
                }
                if (ram == null) recovery = DrawingOpenCoordinator.RamRetry(uri, name, staged.hash)
                val (originalHash, sourceKey, size) = staged
                val selection = selectionFor(originalHash)
                val layerSpec = if (layerRequest == null) selection.specification else requestedSpec
                val packet = packets.resolve(sourceKey, layerSpec, selection.visibility,
                    tryDefaultPacket && ram == null, force || ram != null, largeOpen && !warming, ::prepareDecoder)
                val (key, directory, verification) = packet
                val output = File(root, "$key.scene")
                if (id != serial) throw java.util.concurrent.CancellationException()
                val am = getSystemService(android.app.ActivityManager::class.java)
                val renderer = RendererController(am, output, ram, ramSource, verifier) { id == serial }
                // Queue behind the content-verified record. Only map immutable sections
                // while the serial worker checks the recent copy and save destination.
                val prefetch = if (verification != null && !quiet && !am.isLowRamDevice &&
                    Runtime.getRuntime().availableProcessors() >= 4
                ) SceneCache.prefetchVerified(verifier, candidate, key, verification, { id == serial }) {
                    val info = android.app.ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    if (info.lowMemory || info.availMem - info.threshold < 256L * 1024 * 1024) null
                    else renderer.loadScene(info)
                } else null
                val (original, saveTarget) = try {
                    if (ram != null) {
                        val local = if (readUri == uri && retry?.copy == null)
                            ramLibrarySource(uri, source.origin, staged) else null
                        local to uri
                    } else {
                        val result = openCoordinator.rememberSource(uri, source, input, staged, saved)
                        recovery = DrawingOpenCoordinator.RamRetry(result.second, name, staged.hash, result.first)
                        main.post { if (!isDestroyed) refreshLocalFiles() }
                        SceneCache.makeRoom(root, key,
                            requiredFree = maxOf(512L * 1024 * 1024, size * 24),
                        )
                        result
                    }
                } catch (failure: Throwable) {
                    // Finish any mapping before another open can retire these files.
                    runCatching { prefetch?.join() }
                    throw failure
                }
                val copyMs = SystemClock.elapsedRealtime() - started
                runOnUiThread {
                    if (id == serial) {
                        filename = name
                        status = "DWG okunuyor…"
                    }
                }
                val waitStart = SystemClock.elapsedRealtime()
                val verified = verification?.get()
                val verificationWaitMs = SystemClock.elapsedRealtime() - waitStart
                val mapped = prefetch?.join()
                val mapWaitMs = SystemClock.elapsedRealtime() - waitStart - verificationWaitMs
                var pendingScene: TabScene? = null
                fun retainScene(value: TabScene) {
                    if (id != serial) return
                    val localTarget = saveTarget.takeIf { it.scheme == "file" }?.path?.let(::File)
                    tabManager.put(value, directory, localTarget)
                }
                // Measure only the committed scene, excluding the DWG and transient decoder files.
                fun recordCacheBytes(report: JSONObject) {
                    val sections = directory.retainedFiles().groupBy { it.extension }
                        .mapValues { (_, files) -> files.sumOf { it.length() } }
                    val bytes = sections.values.sum()
                    val outlineFile = OutlineCache.forDrawing(this@MainActivity, sourceKey)
                    val outlines = outlineFile.length()
                    val usage = cacheManager.trim(root, key, outlineFile)
                    main.post {
                        if (id == serial) {
                            usage?.let {
                                report.put("retainedDrawings", it.drawings).put("retainedBytes", it.bytes)
                                    .put("retentionLimitBytes", it.limit)
                            }
                            sections.forEach { (key, size) -> report.put("section_${key}", size) }
                            report.put("sceneCacheBytes", bytes).put("outlineCacheBytes", outlines)
                            directory.snapChecksum?.let { report.put("snapChecksum", it) }
                        }
                    }
                }
                fun display(json: JSONObject, cached: Boolean): SnapIndex {
                    main.post {
                        if (id == serial)
                            status =
                                if (cached) "Kaydedilmiş görüntü okunuyor…"
                                else "Görüntü ekrana yükleniyor…"
                    }
                    val (data, snaps, early) = renderer.prepare(json, cached, mapped, directory, quiet)
                    if (ram == null) SceneCache.touch(root, key)
                    json
                        .put("verificationMs", verified?.second ?: 0L)
                        .put("verificationWaitMs", verificationWaitMs)
                        .put("earlyVerification", candidate == key)
                        .put("copyHashMs", copyMs)
                        .put("mapWaitMs", mapWaitMs)
                        .put("sourceBytes", size)
                        .put("device", Build.MANUFACTURER + " " + Build.MODEL)
                        .put("android", Build.VERSION.RELEASE)
                        .put("engine", json.optString("dwgReader", "Unknown"))
                    if (!BuildConfig.PRODUCTION && BuildConfig.DEBUG && BuildConfig.READER_BENCH)
                        json.put("cacheHit", cached)
                    if (original != null && ram == null && id == serial) {
                        val value = TabScene(data,snaps,json.toString(),original,saveTarget.toString(),originalHash,early,key)
                        if (cached) retainScene(value) else pendingScene = value
                    }
                    publish(data, snaps, json, original, saveTarget, originalHash, early, cached, key,
                        ramCopy = retry?.copy ?: staged.fallbackFile, ramKey = sourceKey)
                    return snaps
                }
                val cached = verified?.first

                if (id != serial) { releaseInput(); ram?.close(); return@execute }
                if (cached != null) {
                    main.post { if (decoder === connection) releaseDecoder() }
                    releaseInput()
                    display(cached, true)
                    recordCacheBytes(cached)
                } else {
                    if (ram == null) {
                        directory.invalidate()
                        output.delete()
                    }
                    val outlines = if (ram == null) OutlineCache.forDrawing(this@MainActivity, sourceKey) else null
                    val broker = DecodeFileBroker(this@MainActivity, input, output, ram, outlines)
                    val packetWriter = if (ram == null && staged.tryExternalReader)
                        ModelPackets.writer(originalHash) else null
                    if (!quiet && layerRequest == null) diagnosticVersion = staged.signature
                    val layerData = StringBuilder()
                    fun receive(code: Int, b: Bundle?) {
                        if (id != serial) return
                        if (code == 5) {
                            layerData.append(b?.getString("layers").orEmpty())
                            return
                        }
                        if (code == 4) {
                            status =
                                when (b?.getString("phase")) {
                                    "decode" -> "DWG okunuyor…"
                                    "geometry" -> "Geometri hazırlanıyor…"
                                    "cache" -> "Görüntü hazırlanıyor…"
                                    "tiles" -> "Görüntü detayları hazırlanıyor…"
                                    else -> status
                                }
                            return
                        }
                        if (code != 1 && code != 2) return
                        val exhausted = broker.storageFull || b?.getBoolean("storageFull") == true
                        val responseMs = SystemClock.elapsedRealtime() - started
                        val failed = code == 2 || exhausted
                        releaseDecoder(success = !failed)
                        if (failed) {
                            if (ram == null && retryStorage(null, exhausted)) return
                            main.removeCallbacks(timedOut)
                            busy = false
                            finishOpen()
                            status = b?.getString("error") ?: "Motor hatası"
                            if (!exhausted) decodeFailure(status)
                            return
                        }
                        worker.execute {
                            try {
                                val json = JSONObject(b!!.getString("json")!!)
                                if (json.has("error")) {
                                    if (id == serial) decodeFailure("scene")
                                    error(json.getString("error"))
                                }
                                if (layerData.isNotEmpty()) {
                                    val metadata = JSONObject(layerData.toString())
                                    for (key in listOf("layers", "gpuMaterials", "gpuMasks")) {
                                        metadata.opt(key)?.let { json.put(key, it) }
                                    }
                                }
                                json.put("layerSpec", layerSpec)
                                json.put("layerFormat", GpuLayers.FORMAT)
                                if (id != serial) return@execute
                                val metadata = json.takeIf { SceneCache.validReport(it::opt) }?.toString()
                                json.put("responseMs", responseMs)
                                json.put("prepareStartMs", SystemClock.elapsedRealtime() - started)
                                val snaps = display(json, false)
                                if (id == serial) diagnosticVersion?.let { AnonymousDwg.decoded(it, json) }
                                if (metadata != null && id == serial) {
                                    broker.commitOutlines()
                                    if (json.optString("dwgReader") == "ACadRust") packetWriter?.publish()
                                }
                                val begin = SystemClock.elapsedRealtime()
                                val committed = ram == null && metadata != null && id == serial && directory.writeTree(snaps) &&
                                    directory.commit(metadata) { id == serial }
                                if (committed) {
                                    recordCacheBytes(json)
                                    pendingScene?.let(::retainScene)
                                } else if (ram == null && id == serial) {
                                    // The mapped scene stays usable even if publication ran out of space.
                                    directory.discardIncomplete()
                                    cacheManager.trim(root, key, OutlineCache.forDrawing(this@MainActivity, sourceKey))
                                }
                                if (!BuildConfig.PRODUCTION) android.util.Log.i("OccScene", "committed=$committed ms=" +
                                    (SystemClock.elapsedRealtime() - begin))
                            } catch (e: Exception) {
                                main.post {
                                    if (id == serial) {
                                        main.removeCallbacks(timedOut)
                                        busy = false
                                        if (ram == null && retryStorage(e)) return@post
                                        finishOpen()
                                        status = e.message ?: "Sahne hatası"
                                    }
                                }
                                if (ram == null) {
                                    directory.invalidate()
                                    directory.discardIncomplete()
                                }
                            } finally {
                                packetWriter?.close()
                                broker.discardOutlines()
                                ram?.close()
                            }
                        }
                    }
                    // This handoff must survive removal of the activity handler's
                    // queued callbacks in onDestroy, even before bindService runs.
                    runOnUiThread {
                        if (id == serial) {
                            drawing?.releaseInactiveTab()
                            retireDecode = { success ->
                                // Enqueue before preparation or any retry on this same worker.
                                worker.execute {
                                    if (success) packetWriter?.retire() else packetWriter?.close()
                                    broker.endDecode(success, directory.takeUnless { isDestroyed })
                                    releaseInput()
                                }
                            }
                            decoder = connection
                            connection.bind(Bundle().apply {
                                putString("input", input.path)
                                putString("trustedPlan", trustedPlan(applicationContext, originalHash))
                                putBoolean("tryExternalReader", staged.tryExternalReader)
                                packetWriter?.let { putBinder("modelWriter", it) }
                                putString("output", output.path)
                                putString("layerOverrides", "ordered:$layerSpec")
                                putBoolean("outlineCache", outlines != null)
                                putBinder("files", broker)
                            }, ::receive)
                        } else {
                            // Never bound. Only the private staging files belong to us.
                            val executor = if (worker.isShutdown) Dispatchers.IO.asExecutor() else worker
                            executor.execute {
                                releaseInput()
                                broker.discardOutlines()
                                ram?.close()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                lookup?.cancelSpeculation()
                releaseInput()
                owned?.close()
                main.post {
                    if (id == serial) {
                        if (decoder === connection) releaseDecoder()
                        if (owned == null && retryStorage(e)) return@post
                        main.removeCallbacks(timedOut)
                        busy = false
                        finishOpen()
                        status = e.message ?: "Dosya açılamadı"
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode != android.view.KeyEvent.KEYCODE_ESCAPE) return super.onKeyUp(keyCode, event)
        if (!event.isCanceled) onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun onPause() {
        rememberViewport()
        drawing?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        drawing?.onResume()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            ModelPackets.clear()
            tabManager.clear()
            if (!busy) layerScenes.reset()
        }
    }

    override fun onDestroy() {
        ModelPackets.clear()
        layerScenes.reset()
        tabManager.clear()
        DrawingSync.activeUri = null
        requests.cancel()
        main.removeCallbacksAndMessages(null)
        releaseDecoder()
        scene = null
        snapIndex = null
        drawing?.clear()
        drawing = null
        verifier.shutdown()
        worker.shutdown()
        super.onDestroy()
    }
}
