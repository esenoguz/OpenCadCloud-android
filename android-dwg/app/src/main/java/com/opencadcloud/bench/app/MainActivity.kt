package com.opencadcloud.bench

import android.content.Intent
import android.net.Uri
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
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

class MainActivity : ComponentActivity() {
    private var volatileJob: RamScene? = null
    private var decoderBound = false
    private var decoderRequest: Bundle? = null
    private val decoderConnection =
        object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, binder: IBinder) {
                val request = decoderRequest ?: return
                decoderRequest = null
                try {
                    Messenger(binder).send(Message.obtain().apply { data = request })
                } catch (error: Exception) {
                    releaseDecoder()
                    busy = false
                    finishOpen()
                    status = "Çizim motoruna bağlanılamadı."
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) {
                releaseDecoder()
                if (busy) {
                    requests.cancel()
                    busy = false
                    finishOpen()
                    status = "Çizim motoru sistem tarafından kapatıldı. Dosya değiştirilmedi."
                }
            }
        }

    private fun finishOpen() {
        // A failed tab switch must never leave the previous drawing under the new filename.
        if (scene == null) drawing?.clear() else drawing?.hideTabFrame()
        markupPresented?.also {
            markupPresented = null
            it()
        }
    }

    private fun releaseDecoder() {
        volatileJob?.close()
        volatileJob = null
        decoderRequest = null
        if (decoderBound) {
            decoderBound = false
            runCatching { unbindService(decoderConnection) }
        }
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
    private var markupRefreshPending = false
    private var quietReload by mutableStateOf(false)
    private var viewportUri: Uri? = null
    private val viewportPrefs by lazy { getSharedPreferences("drawing-viewports", MODE_PRIVATE) }
    private var busy by mutableStateOf(false)
    private var reportText by mutableStateOf("")
    private var drawing: DrawingView? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val verifier = Executors.newSingleThreadExecutor()
    private var modelScale by mutableStateOf(1.0)
    private var drawingUnit by mutableStateOf(0)
    private var scene: RenderScene? by mutableStateOf(null)
    private var snapIndex: SnapIndex? = null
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
                activateTab(existing.key)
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
        session = session.opening(existingTab, replace)
        lastUri = uri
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
        drawing?.releaseInactiveTab()
        tabManager.retain(tabs)
        if (!selected) return
        val next = tabs.current
        if (next == null) closeDrawing()
        else startDocument(Uri.parse(next.source),next.name,false,existingTab=next.key)
    }

    private fun documentReady() {
        val target = lastUri ?: return
        val source = currentOriginal?.let(Uri::fromFile) ?: target
        val tab = DocumentTab(tabManager.documentKey(target), source.toString(), filename)
        session = session.presented(tab, quietReload)
        tabManager.retain(tabs)
    }
    private val drawingOrigins by lazy { getSharedPreferences("drawing-origins", MODE_PRIVATE) }
    private val requests = DrawingRequests()
    private val serial get() = requests.serial
    private var started = 0L
    private var lastReport = JSONObject()
    private var drawingLayers by mutableStateOf(emptyList<DwgLayer>())
    private var layerVisibility by mutableStateOf(LayerVisibility())
    private val layerViews = mutableMapOf<String, LayerView>()
    private val layerScenes by lazy { LayerScenes(applicationContext) }

    private fun changeLayers(next: LayerVisibility) {
        val target = lastUri ?: return
        if (busy || saving || scene == null) return
        val key = target.toString()
        if (next.overrides == layerVisibility.overrides) {
            layerVisibility = next
            layerViews[key] = LayerView(next, layerViews[key]?.specification.orEmpty())
            return
        }
        // Reuse the verified local original and camera. No writer or Cloud refresh is involved.
        val frame = draftBinding?.frame ?: listOf(lastReport.optDouble("modelOriginX"),
            lastReport.optDouble("modelOriginY"), modelScale).joinToString(":")
        val selection = LayerView(next, next.specification(frame))
        val requestId = serial
        quietReload = true
        busy = true
        layerScenes.select(next) { prepared ->
            if (requestId != serial || isDestroyed) return@select
            busy = false
            if (prepared == null) {
                open(currentOriginal?.let(Uri::fromFile) ?: target, false, filename, quiet = true,
                    layerRequest = selection)
                return@select
            }
            // Keep the previous scene and snap index together until the replacement is ready.
            scene = prepared.data
            snapIndex = prepared.snaps
            drawing?.snapIndex = prepared.snaps
            tabManager.present(currentOriginal, target, layerCacheKey("view-$requestId", selection.specification))
            drawing?.layerScene(prepared)
            layerVisibility = next
            layerViews[key] = selection
        }
    }
    private var accuracy by mutableStateOf(DrawingAccuracy.read(lastReport))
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
        AppLanguage.initialize(applicationContext)
        if (!supportsVulkan) {
            android.app.AlertDialog.Builder(this)
                .setTitle("OpenCadCloud · Vulkan 1.1+")
                .setMessage(getString(R.string.vulkan_required))
                .setPositiveButton(ui("Kapat")) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        DrawingSync.schedule(applicationContext)
        PhotoReconnect.start(applicationContext)
        lifecycleScope.launch {
            CloudSessionStore.changes.collectLatest {
                drawing?.releaseInactiveTab()
                recentFiles = emptyList()
                val access = withContext(Dispatchers.IO) { documentAccess.snapshot() }
                val selected = lastUri
                val bound = draftBinding?.uri?.let(Uri::parse)
                if ((selected != null && !access(selected)) || (bound != null && !access(bound))) {
                    busy = false
                    saving = false
                    markupPresented = null
                    markupRefreshPending = false
                    details = false
                    closeDrawing()
                }
                choice?.takeUnless { access(it.uri) }?.let {
                    choice = null
                    it.cancelled()
                }
                session = session.copy(tabs = tabs.filterSources { access(Uri.parse(it)) })
                tabManager.retain(tabs)
                refreshLocalFiles()
            }
        }
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            // A second attachment can arrive while decoding or saving the first.
            // Leave lastUri bound to the current document until the handoff.
            LaunchedEffect(deferredIntentUri, busy, saving, choice) {
                if (!busy && !saving && choice == null) deferredIntentUri?.let {
                    deferredIntentUri = null
                    openIntentUri(it)
                }
            }
            LaunchedEffect(busy, openingTab) {
                if (!busy && openingTab && !rendererFailed) {
                    session = session.finishOpening()
                    val previous = tabs.current
                    if (previous != null) {
                        android.widget.Toast.makeText(this@MainActivity, status, android.widget.Toast.LENGTH_LONG).show()
                        lastUri = Uri.parse(previous.source)
                        open(requireNotNull(lastUri), false, previous.name)
                    }
                }
            }
            var light by remember { mutableStateOf(preferences.getBoolean("light", true)) }
            DrawingWindowTheme(window, light) {
                LocalizedUi { AdaptiveAppLayout {
                    PocketUi(
                        filename,
                        status,
                        busy,
                        controls = ViewerControls(
                            quietReload = quietReload,
                            switchingTab = busy && switchingTo != null,
                            viewerRequest = viewerRequest,
                            tabs = session.displayedTabs,
                            onSelectTab = ::activateTab,
                            onCloseTab = ::dismissTab,
                            modelScale = modelScale,
                            unitCode = drawingUnit,
                            createView = { createDrawingView(light) },
                        ),
                        loaded = scene != null,
                        draftBinding = draftBinding,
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
                        onCloudDestination = { done ->
                            val uri = lastUri
                            worker.execute {
                                val target =
                                    uri?.let {
                                        drawingOrigins
                                            .getString(it.toString(), null)
                                            ?.let(Uri::parse) ?: it
                                    }
                                val result = runCatching {
                                    target?.let { DrawingSync(applicationContext).destination(it) }
                                }
                                main.post { done(result) }
                            }
                        },
                        onQueueCloud = { destination, done ->
                            val uri = lastUri
                            val name = filename
                            val source = currentOriginal
                            if (uri != null && source != null)
                                worker.execute {
                                    val target =
                                        drawingOrigins
                                            .getString(uri.toString(), null)
                                            ?.let(Uri::parse) ?: uri
                                    val result = runCatching {
                                        DrawingSync(applicationContext)
                                            .enqueue(target, name, source, destination)
                                    }
                                    main.post {
                                        localMessage =
                                            result.exceptionOrNull()?.message
                                                ?: "Buluta yükleme sıraya alındı."
                                        done(result)
                                    }
                                }
                            else done(Result.failure(IllegalStateException("Bulut bağlantısı okunamadı.")))
                        },
                        onCoordinateList = { done ->
                            val source = draftBinding
                            if (source == null) done(Result.failure(IllegalStateException(ui("Çizim açılamadı"))))
                            else listCatalog(drawings = true, tables = true, parse = { json, _, _, _ ->
                                coordinateCatalog(json, source)
                            }, done = done)
                        },
                        onPenList = { source, done ->
                            val handles = lastReport.optJSONArray("penHandles")
                            if (handles == null || handles.length() == 0) done(Result.success(emptyList()))
                            else if (source != draftBinding) done(Result.failure(IllegalStateException("Çizim değişti.")))
                            else listCatalog(drawings = true, pens = true, parse = { json, x, y, scale ->
                                val visible = (0 until handles.length()).map { handles.getLong(it) }.toSet()
                                val previous = DraftJournal(applicationContext, source, "pen").committedPen()
                                savedPens(json, visible, previous, x, y, scale)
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
                        onDraftSave = { command, done -> saveDraft(command, done) },
                        onDraftList = { done -> listDrafts(done) },
                        onMarkupSave = { a, b, note, color, done ->
                            saveMarkup(a, b, note, color, done)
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
                        onMarkupClose = {
                            if (markupRefreshPending && !saving) {
                                markupRefreshPending = false
                                lastUri?.let { open(it, false, filename, quiet = true) }
                            }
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
                        light = light,
                        onTheme = {
                            light = it
                            preferences.edit().putBoolean("light", it).apply()
                            drawing?.setLight(it)
                        },
                        onDocumentOpen = { uri, name ->
                            requestDrawing(uri, name)
                        },
                        onOpen = { picker.launch(arrayOf("*/*")) },
                        onReport = { details = true },
                        onCloudOpen = { file, name ->
                            requestDrawing(file, name, true)
                        },
                    )
                    choice?.let { request ->
                        DocumentChoice(tabs.current?.name.orEmpty(), request.name ?:
                            request.uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.endsWith(".dwg",true) }) { keep ->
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
                            canClose = !saving,
                            onRetry = { drawing?.retry() },
                            onClose = {
                                rendererFailed = false
                                closeDrawing()
                            },
                        )
                    }
                    if (details) {
                        DrawingReportDialog(
                            accuracy = accuracy,
                            status = status,
                            reportText = reportText,
                            canDecode = !busy && lastUri != null,
                            onShare = { startActivity(drawingReportChooser(filename, reportText)) },
                            onDecode = {
                                details = false
                                lastUri?.let { open(it, true) }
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
            lifecycleScope.launch {
                val account = CloudSessionStore.changes.value
                val allowed = withContext(Dispatchers.IO) {
                    val access = documentAccess.snapshot()
                    restored.filterSources { access(Uri.parse(it)) } to target?.takeIf(access)
                }
                if (generation != serial || account != CloudSessionStore.changes.value) return@launch
                session = DrawingSession(tabs = allowed.first)
                allowed.second?.let { startDocument(it, tabs.current?.name, false) }
            }
        } else {
            intent?.let(::openIncomingDrawing)
        }
    }

    private fun createDrawingView(light: Boolean): DrawingView =
        DrawingView(
                this,
                { error ->
                    android.util.Log.e("OpenCadCloudRenderer", "Vulkan failure", error)
                    rendererFailed = true
                    busy = false
                    finishOpen()
                },
                { rendered ->
                    if (rendered === scene) rendererFailed = false
                    if (
                        rendered === scene &&
                            !lastReport.optBoolean("preview", false)
                    ) {
                        documentReady()
                        layerScenes.warm()
                        busy = false
                        if (!quietReload) viewerRequest++
                        finishOpen()
                        status = "Çizim hazır"
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    lastReport.put("firstFrameTotalMs", elapsed)
                    android.util.Log.i("OpenCadCloudBench", lastReport.toString())
                    reportText = lastReport.toString(2)
                },
            )
            .also {
                drawing = it
                if (busy && scene == null) it.prepareDevice()
                it.setLight(light)
                it.snapIndex = snapIndex
                scene?.let(it::scene)
            }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberViewport()
        // An explicit null records a closed drawing and prevents reopening the launch URI.
        // One-shot attachment grants can expire with the process. The verified internal copy
        // remains readable; drawingOrigins still resolves its original save destination.
        val resumeUri = currentOriginal?.takeIf { it.isFile }?.let(Uri::fromFile) ?: lastUri
        outState.putString("documentUri", tabs.current?.source ?: resumeUri?.toString())
        outState.putString("documentTabs", tabs.encode())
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
        if (busy || saving || choice != null) {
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

    private fun pinShortcut() {
        if (busy || saving || scene == null) return
        val shortcuts = DrawingShortcuts(this)
        if (!shortcuts.supported()) {
            localMessage = "Telefonun ana ekran uygulaması kısayol eklemeyi desteklemiyor."
            return
        }
        val source = currentOriginal ?: return
        val name = filename
        val external = lastUri
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val target =
                    if (external != null && android.provider.DocumentsContract.isTreeUri(external))
                        external
                    else {
                        // Retain the exact snapshot bound to this document, even after saving
                        // a new revision. Equal bytes do not imply a shared destination.
                        check(source.isFile)
                        Uri.fromFile(source)
                    }
                main.post {
                    try {
                        localMessage =
                            if (shortcuts.request(target, name))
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

    private fun refreshLocalFiles() {
        val revision = CloudSessionStore.changes.value
        worker.execute {
            val files = localDrawings.list()
            val access = documentAccess.snapshot()
            val recent = recentDrawings.list().filter { access(Uri.fromFile(it.file)) }
            main.post {
                if (revision != CloudSessionStore.changes.value || isDestroyed) return@post
                savedFiles = files
                recentFiles = recent
            }
        }
    }

    private fun ramNotice() =
        ui("Depolama alanı yetersiz. Çizim bellekte açıldı. Kalıcı kopya oluşturulmadı.")

    private fun rememberViewport() {
        if (scene?.volatileStorage == true) return
        val uri = viewportUri ?: return
        val t = drawing?.transform ?: return
        if (scene == null || t.width <= 1 || t.height <= 1) return
        val value =
            DrawingViewport.capture(
                t,
                lastReport.optDouble("modelOriginX", Double.NaN),
                lastReport.optDouble("modelOriginY", Double.NaN),
                modelScale,
            ) ?: return
        viewportPrefs
            .edit()
            .putString(
                drawingOrigins.getString(uri.toString(), null) ?: uri.toString(),
                org.json.JSONArray(listOf(value.x, value.y, value.unitsPerZoom)).toString(),
            )
            .apply()
    }

    private fun closeDrawing() {
        DrawingSync.activeUri = null
        DrawingSync.schedule(applicationContext)
        if (busy || saving) return
        rememberViewport()
        session = DrawingSession()
        layerScenes.reset()
        tabManager.clear()
        requests.cancel()
        releaseDecoder()
        drawing?.clear()
        scene = null
        snapIndex = null
        currentOriginal = null
        lastUri = null
        filename = "OpenCadCloud · Motor testi"
        status = "DWG seçerek başlayın"
        metrics = ""
        rendererFailed = false
        reportText = ""
        lastReport = JSONObject()
        drawingLayers = emptyList()
        layerVisibility = LayerVisibility()
        layerViews.clear()
        localMessage = ""
    }

    private fun saveDraft(command: DraftCommand, done: (String?) -> Unit) {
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
        )
    }

    private fun saveMarkup(
        a: MeasurePoint,
        b: MeasurePoint,
        note: String,
        color: Int,
        done: (String?) -> Unit,
    ) {
        val rect =
            markupRect(a, b)
                ?: run {
                    done("Çizimi yeniden açıp tekrar deneyin.")
                    return
                }
        persistMarkup(rect, note, color, 0, false, done)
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
            delete, drawing, batch, saveBinding, submittedDrafts, savedText)
        val accountRevision = CloudSessionStore.changes.value
        DrawingSaveCoordinator.save(applicationContext, request).whenComplete { result, problem ->
            main.post {
                if (!isDestroyed && id == serial) {
                    if (problem != null) {
                        saving = false
                        done(problem.message ?: "Kayıt doğrulanamadı. Orijinal dosya korundu.")
                    } else if (accountRevision != CloudSessionStore.changes.value) {
                        saving = false
                        refreshLocalFiles()
                        done(null)
                    } else {
                        refreshLocalFiles()
                        session = session.copy(
                            binding = saveBinding?.copy(uri = result.target.toString(), revision = result.hash)
                        )
                        currentOriginal = result.source
                        lastUri = result.target
                        if (submittedDrafts.isNotEmpty()) {
                            markupRefreshPending = true
                            saving = false
                            done(null)
                        } else {
                            markupPresented = { saving = false; done(null) }
                            open(result.target, false, name, quiet = true)
                        }
                        if (result.message.isNotEmpty()) localMessage = result.message
                    }
                }
            }
        }
    }

    private fun listDrafts(done: (Result<List<DraftEntry>>) -> Unit) =
        listCatalog(drawings = true, parse = ::readDraftCatalog, done = done)

    private fun listMarkups(done: (Result<List<MarkupEntry>>) -> Unit) {
        if (!busy && !saving && currentOriginal != null) {
            markupCatalog.get(draftBinding)?.let {
                if (BuildConfig.DEBUG && android.util.Log.isLoggable("OccCatalog", android.util.Log.DEBUG))
                    android.util.Log.d("OccCatalog", "cache hit")
                done(Result.success(it))
                return
            }
        }
        listCatalog(drawings = false, parse = ::readMarkupCatalog) { result ->
            result.onSuccess { markupCatalog.remember(draftBinding, it) }
            done(result)
        }
    }

    private fun <T> listCatalog(
        drawings: Boolean,
        tables: Boolean = false,
        pens: Boolean = false,
        parse: (String, Double, Double, Double) -> List<T>,
        done: (Result<List<T>>) -> Unit,
    ) {
        val source = currentOriginal
        if (busy || saving || source == null) {
            done(Result.failure(IllegalStateException("Çizimin hazır olmasını bekleyin.")))
            return
        }
        val binding = draftBinding
        val generation = serial
        val trace = BuildConfig.DEBUG && android.util.Log.isLoggable("OccCatalog", android.util.Log.DEBUG)
        val started = SystemClock.elapsedRealtime()
        val ox = lastReport.optDouble("modelOriginX", Double.NaN)
        val oy = lastReport.optDouble("modelOriginY", Double.NaN)
        val scale = modelScale
        if (drawings && (!ox.isFinite() || !oy.isFinite() || !scale.isFinite() || scale <= 0)) {
            done(Result.failure(IllegalStateException("Çizimi yeniden açın.")))
            return
        }
        saving = true
        worker.execute {
            val folder = File(noBackupFilesDir, "markup-jobs/" + java.util.UUID.randomUUID())
            try {
                check(folder.mkdirs()) { "Geçici klasör oluşturulamadı." }
                val copy = source.copyTo(File(folder, "input.dwg"), bufferSize = 128 * 1024)
                require(copy.length() in 1..128L * 1024 * 1024) {
                    "Açıklama listesi için dosya boyutu sınırı aşıldı."
                }
                val staged = SystemClock.elapsedRealtime()
                main.post {
                    val writer = MarkupWriter(applicationContext)
                    val callback: (String?) -> Unit = { problem ->
                        val listed = SystemClock.elapsedRealtime()
                        worker.execute {
                            val result = runCatching {
                                check(problem == null) { problem!! }
                                parse(File(folder, "markups.json").readText(), ox, oy, scale)
                            }
                            folder.deleteRecursively()
                            main.post {
                                saving = false
                                if (generation == serial && binding == draftBinding && source == currentOriginal) {
                                    if (trace) android.util.Log.d("OccCatalog",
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
                    if (pens) writer.pens(folder, callback)
                    else if (tables) writer.coordinates(folder, callback)
                    else if (drawings) writer.drawings(folder, callback) else writer.list(folder, callback)
                }
            } catch (e: Exception) {
                folder.deleteRecursively()
                main.post {
                    saving = false
                    done(Result.failure(e))
                }
            }
        }
    }

    private fun saveLocal() {
        if (busy || saving || scene == null) return
        val source = currentOriginal ?: return
        val name = filename
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val saved = localDrawings.save(name) { source.inputStream() }
                CadTextGlyphs.copySidecar(source, saved.drawing.file)
                val files = localDrawings.list()
                main.post {
                    savedFiles = files
                    localMessage =
                        if (saved.added) "Dosyalarım’a kaydedildi."
                        else "Bu DWG zaten Dosyalarım’da kayıtlı."
                }
            } catch (e: Exception) {
                main.post { localMessage = e.message ?: "Dosya kaydedilemedi." }
            } finally {
                main.post { saving = false }
            }
        }
    }

    private fun shareLink() {
        if (busy || saving || scene == null) return
        val source = currentOriginal ?: return
        val opened = lastUri ?: return
        val target = drawingOrigins.getString(opened.toString(), null)?.let(Uri::parse) ?: opened
        val name = filename
        saving = true
        localMessage = "Paylaşım bağlantısı hazırlanıyor…"
        worker.execute {
            val result = runCatching {
                DrawingSync(applicationContext).shareLink(target, name, source)
            }
            main.post {
                saving = false
                result.fold(
                    { link ->
                        localMessage = ""
                        try {
                            startActivity(drawingLinkChooser(name, link))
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
        val source = currentOriginal ?: return
        val name = filename
        saving = true
        localMessage = ""
        worker.execute {
            try {
                val uri = createDrawingShareSnapshot(name, source)
                main.post {
                    try {
                        startActivity(drawingFileChooser(name, uri))
                    } catch (e: Exception) {
                        localMessage = "Paylaşım açılamadı."
                    } finally {
                        saving = false
                    }
                }
            } catch (e: Exception) {
                main.post {
                    saving = false
                    localMessage = e.message ?: "Dosya paylaşılamadı."
                }
            }
        }
    }

    private fun open(uri: Uri, force: Boolean, sourceName: String? = null, quiet: Boolean = false,
                     ramRetry: Boolean = false, refreshCloud: Boolean = false, fallback: File? = null,
                     layerRequest: LayerView? = null) {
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
            val target = withContext(Dispatchers.IO) {
                runCatching { documentAccess.resolve(uri) }.getOrNull()
            }
            if (!requests.accepts(request)) return@launch
            busy = false
            if (generation != CloudSessionStore.changes.value) {
                open(uri, force, sourceName, quiet, ramRetry, refreshCloud, fallback, layerRequest)
                return@launch
            }
            if (target == null) {
                lastUri = null
                status = ui("Dosya açılamadı")
                return@launch
            }
            lastUri = target
            val copy = if (target != uri && uri.scheme == "file") uri.path?.let(::File) else null
            openResolved(target, force, sourceName, quiet, ramRetry, refreshCloud, copy ?: fallback, layerRequest)
        }
    }

    private fun openResolved(uri: Uri, force: Boolean, sourceName: String?, quiet: Boolean,
                             ramRetry: Boolean, refreshCloud: Boolean, fallback: File?,
                             layerRequest: LayerView?) {
        DrawingSaveCoordinator.pending?.let { transaction ->
            if (busy) return
            busy = true
            status = "Devam eden kayıt tamamlanıyor…"
            transaction.whenComplete { _, _ -> main.post {
                if (!isDestroyed) { busy = false; open(uri, force, sourceName, quiet, ramRetry, refreshCloud, fallback, layerRequest) }
            } }
            return
        }
        val activeTarget = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
        val selection = layerRequest ?: layerViews[activeTarget] ?: LayerView()
        val layerSpec = selection.specification
        fun packetSpec(spec: String) = "ordered-xclip2-v${GpuLayers.FORMAT}/$spec"
        // Reopening a tab must not repack an independently switchable layer.
        // A fallback requested by the visibility worker needs the exact subset.
        val tryDefaultPacket = layerRequest == null && layerSpec.isNotEmpty() && !force && !ramRetry
        DrawingSync.activeUri = activeTarget
        if (busy) return
        rememberViewport()
        val savedViewport =
            viewportPrefs
                .getString(drawingOrigins.getString(uri.toString(), null) ?: uri.toString(), null)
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
            currentOriginal = null
            drawing?.clear(keepFrame = keepTab)
            if (!keepTab && !ramRetry) drawing?.prepareDevice()
        }
        val timedOut = Runnable {
            if (id == serial && busy) {
                requests.cancel()
                releaseDecoder()
                busy = false
                finishOpen()
                status = "Motor yanıt vermedi veya bellek sınırına ulaştı. Daha küçük DWG deneyin."
            }
        }
        fun retryStorage(cause: Throwable?, exhausted: Boolean = false): Boolean {
            if (ramRetry || id != serial) return false
            if (!exhausted && cause?.isStorageFull() != true &&
                noBackupFilesDir.usableSpace >= 128L * 1024 * 1024) return false
            main.removeCallbacks(timedOut)
            busy = false
            android.util.Log.i("OccRam", "retryAfterStorageFailure=true")
            open(uri, force, sourceName, quiet, ramRetry = true, fallback = fallback, layerRequest = layerRequest)
            return true
        }
        val retainedSource = switchingTo?.takeIf { !force && !ramRetry && !refreshCloud && !quiet }
            ?.let { key -> tabs.items.firstOrNull { it.key == key } }
            ?.let { Uri.parse(it.source) }?.takeIf { it.scheme == "file" }?.path?.let(::File)
        fun publish(data: RenderScene, snaps: SnapIndex, json: JSONObject, original: File?,
                    saveTarget: Uri, originalHash: String, early: VulkanScene?, cached: Boolean,
                    sceneKey: String) {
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
                scene = data
                lastReport = json
                drawingLayers = inventory
                data.gpuLayers?.update(selection.visibility.hiddenIds(inventory))
                layerVisibility = selection.visibility
                layerViews[saveTarget.toString()] = selection
                accuracy = DrawingAccuracy.read(json)
                status = "Görüntü ekrana yükleniyor…"

                metrics =
                    if (cached) "Önbellek · ${json.optInt("segments")} çizgi"
                    else
                        "DWG ${json.optLong("decodeMs")} ms · Hazırlık ${json.optLong("geometryMs")} ms · ${json.optInt("segments")} çizgi"
                val binding = if (original == null) null else DraftBinding(
                    saveTarget.toString(),
                    originalHash,
                    "${json.optDouble("modelOriginX")}:${json.optDouble("modelOriginY")}:$modelScale",
                )
                session = session.copy(binding = binding)
                if (original != null && binding != null && !data.volatileStorage) {
                    layerScenes.attach(original, binding, inventory, decodedVisibility, json.optString("currentLayerId"),
                        RendererController.Prepared(data, snaps, early))
                }
                currentOriginal = original
                if (original == null) localMessage = ramNotice()
                lastUri = saveTarget
                DrawingSync.activeUri = saveTarget.toString()
                reportText = json.toString(2)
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
                val cover = tabManager.present(original, saveTarget, sceneKey)
                if (retainedSource != null && restore != null && drawing?.showTabFrame(cover, restore) == true) {
                    json.put("tabPreviewMs",SystemClock.elapsedRealtime()-started)
                }
                drawing?.scene(data, true, restore, early, tabManager.displayed)
            }
        }
        main.postDelayed(timedOut, 330000)
        worker.execute {
            val skipEarly = java.util.concurrent.atomic.AtomicBoolean(false)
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
                        val report = JSONObject(hot.report).put("memoryTab",true)
                        val hotSpec = report.optString("layerSpec")
                        if (hotSpec == layerSpec || (tryDefaultPacket && hotSpec.isEmpty() &&
                            canReuseDefaultLayers(selection.visibility, hot.scene.gpuLayers, report.drawingLayers()))) {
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
                val source = openCoordinator.describe(uri, sourceName, ramRetry)
                val name = source.name
                val hint = if (ramRetry || layerSpec.isNotEmpty()) null else SceneCache.candidateKey(
                    File(filesDir, "recent-drawings"), source.aliases, source.sizeHint,
                )?.let { layerCacheKey(it, packetSpec(layerSpec)) }
                if (id != serial) return@execute
                val ram = if (cacheManager.needsRam(source.sizeHint, hint, quiet, ramRetry)) RamScene() else null
                owned = ram
                val root = cacheManager.workspace(id, ram, source.sizeHint)
                fun verify(dir: SceneDirectory, speculative: Boolean, expected: String = layerSpec) = verifier.submit<Pair<JSONObject?, Long>> {
                    val begin = SystemClock.elapsedRealtime()
                    val value = dir.read { id == serial && !(speculative && skipEarly.get()) }?.let { raw ->
                        try {
                            JSONObject(raw).takeIf { it.has("layers") && it.has("gpuMaterials") && it.has("gpuMasks") && it.optBoolean("orderedGpu") &&
                                it.optInt("layerFormat") == GpuLayers.FORMAT && it.optString("layerSpec") == expected &&
                                SceneCache.validReport(it::opt) }
                        } catch (_: org.json.JSONException) {
                            null
                        }
                    }
                    value to (SystemClock.elapsedRealtime() - begin)
                }
                val candidate = if (force || ram != null) null else hint
                val early = candidate?.let { verify(SceneDirectory(root, it), true) }
                val input = if (ram != null) File(root, "input-$id.dwg")
                    else File.createTempFile("input-", ".dwg", root).also { stagedInput = it }
                val ramSource = ram?.let { SceneInput(it::input) }
                val staged = openCoordinator.stage(uri, fallback, input, source.sizeHint, ram, ramSource) { id == serial }
                val (originalHash, sourceKey, size) = staged
                // Check against the staged content hash and this packet's own
                // dependency proof. Never infer compatibility from a URI.
                val defaultKey = layerCacheKey(sourceKey, packetSpec(""))
                val reusable = if (tryDefaultPacket && ram == null) {
                    verify(SceneDirectory(root, defaultKey), false, "").takeIf { task ->
                        val report = task.get().first ?: return@takeIf false
                        try {
                            canReuseDefaultLayers(selection.visibility, GpuLayers.read(report), report.drawingLayers())
                        } catch (_: org.json.JSONException) {
                            false
                        }
                    }
                } else null
                val key = if (reusable != null) defaultKey else layerCacheKey(sourceKey, packetSpec(layerSpec))
                val output = File(root, "$key.scene")
                val directory = SceneDirectory(root, key)
                // Never accept a speculative result based on URI, size or name.
                val verification = when {
                    force || ram != null -> null
                    reusable != null -> reusable
                    else -> SceneCache.verifiedTask(candidate, key, early) {
                        skipEarly.set(true)
                        verify(directory, false)
                    }
                }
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
                    if (ram != null) null to uri else {
                        val result = openCoordinator.rememberSource(uri, source, input, staged)
                        main.post { if (!isDestroyed) refreshLocalFiles() }
                        SceneCache.makeRoom(root, key,
                            requiredFree = maxOf(512L * 1024 * 1024, size * 24),
                            budget = 1024L * 1024 * 1024,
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
                        .put(
                            "engine",
                            "LibreDWG 0.14 + OpenCadCloud patched source; direct-reader subset v3 text, fills and colors",
                        )
                    if (original != null && ram == null && id == serial) {
                        val value = TabScene(data,snaps,json.toString(),original,saveTarget.toString(),originalHash,early,key)
                        if (cached) retainScene(value) else pendingScene = value
                    }
                    publish(data, snaps, json, original, saveTarget, originalHash, early, cached, key)
                    return snaps
                }
                val cached = verified?.first

                if (id != serial) { releaseInput(); ram?.close(); return@execute }
                if (cached != null) {
                    releaseInput()
                    display(cached, true)
                } else {
                    if (ram == null) {
                        directory.invalidate()
                        output.delete()
                    }
                    val outlines = if (ram == null) OutlineCache.forDrawing(this@MainActivity, sourceKey) else null
                    val broker = DecodeFileBroker(this@MainActivity, input, output, ram, outlines)
                    val layerData = StringBuilder()
                    val receiver =
                        object : ResultReceiver(main) {
                            override fun onReceiveResult(code: Int, b: Bundle?) {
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
                                val failed = code == 2 || exhausted
                                worker.execute {
                                    releaseInput()
                                    if (failed) {
                                        broker.discardOutlines()
                                        if (ram == null) directory.discardIncomplete()
                                    }
                                }
                                if (!failed) volatileJob = null
                                releaseDecoder()
                                if (failed) {
                                    if (ram == null && retryStorage(null, exhausted)) return
                                    main.removeCallbacks(timedOut)
                                    busy = false
                                    finishOpen()
                                    status = b?.getString("error") ?: "Motor hatası"
                                    return
                                }
                                worker.execute {
                                    try {
                                        val json = JSONObject(b!!.getString("json")!!)
                                        if (json.has("error")) error(json.getString("error"))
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
                                        val snaps = display(json, false)
                                        if (metadata != null && id == serial) broker.commitOutlines()
                                        val begin = SystemClock.elapsedRealtime()
                                        val committed = ram == null && metadata != null && id == serial && directory.writeTree(snaps) &&
                                            directory.commit(metadata) { id == serial }
                                        if (committed) pendingScene?.let(::retainScene)
                                        android.util.Log.i("OccScene", "committed=$committed ms=" +
                                            (SystemClock.elapsedRealtime() - begin))
                                    } catch (e: Exception) {
                                        main.post {
                                            if (id == serial) {
                                                main.removeCallbacks(timedOut)
                                                busy = false
                                                finishOpen()
                                                if (ram == null && retryStorage(e)) return@post
                                                status = e.message ?: "Sahne hatası"
                                            }
                                        }
                                        if (ram == null) {
                                            directory.invalidate()
                                            directory.discardIncomplete()
                                        }
                                    } finally {
                                        broker.discardOutlines()
                                        ram?.close()
                                    }
                                }
                            }
                        }
                    main.post {
                        if (id == serial) {
                            volatileJob = ram
                            drawing?.releaseInactiveTab()
                            val service = Intent(this, DecodeService::class.java)
                            decoderRequest =
                                Bundle().apply {
                                    putString("input", input.path)
                                    putString("output", output.path)
                                    putString("layerOverrides", "ordered:$layerSpec")
                                    putBoolean("outlineCache", outlines != null)
                                    putParcelable("receiver", receiver)
                                    putBinder(
                                        "files",
                                        broker,
                                    )
                                }
                            decoderBound =
                                bindService(
                                    service,
                                    decoderConnection,
                                    android.content.Context.BIND_AUTO_CREATE,
                                )
                            if (!decoderBound) {
                                releaseDecoder()
                                busy = false
                                finishOpen()
                                worker.execute { releaseInput() }
                                status = "Çizim motoru başlatılamadı."
                            }
                        } else {
                            if (!worker.isShutdown) worker.execute { releaseInput() }
                            ram?.close()
                        }
                    }
                }
            } catch (e: Exception) {
                skipEarly.set(true)
                releaseInput()
                owned?.close()
                main.post {
                    if (id == serial) {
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
            tabManager.clear()
            if (!busy) layerScenes.reset()
        }
    }

    override fun onDestroy() {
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
