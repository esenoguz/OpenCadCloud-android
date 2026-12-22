package com.opencadcloud.bench

import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs
import com.opencadcloud.bench.session.DrawingRequests
import com.opencadcloud.bench.session.DrawingSession
import java.io.File
import java.security.MessageDigest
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
                    finishMarkupPreview()
                    status = "Çizim motoruna bağlanılamadı."
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) {
                releaseDecoder()
                if (busy) {
                    requests.cancel()
                    busy = false
                    finishMarkupPreview()
                    status = "Çizim motoru sistem tarafından kapatıldı. Dosya değiştirilmedi."
                }
            }
        }

    private fun finishMarkupPreview() {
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
    private val tabCache = TabSceneCache()

    private fun tabBudget(): Long {
        val am = getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        return TabSceneCache.budget(
            DecoderMemory.sceneBytes(info.totalMem,info.availMem,info.threshold,am.isLowRamDevice),
            free, info.lowMemory || am.isLowRamDevice
        )
    }

    private fun pruneTabs() {
        tabCache.retain(tabs.items.mapNotNull {
            Uri.parse(it.source).takeIf { uri -> uri.scheme=="file" }?.path?.let(::File)
        }.toSet())
    }

    private val tabs get() = session.tabs
    private data class Incoming(val uri: Uri, val name: String?, val refresh: Boolean,
                                val accepted: () -> Unit, val cancelled: () -> Unit)
    private var choice by mutableStateOf<Incoming?>(null)
    private val openingTab get() = session.openingTab
    private val switchingTo get() = session.switchingTo

    private fun documentKey(uri: Uri): String {
        val source = drawingOrigins.getString(uri.toString(), null)?.let(Uri::parse) ?: uri
        // The Android picker and a linked tree grant can point at the same document.
        if (source.scheme == "content" && "document" in source.pathSegments) {
            runCatching {
                val id = android.provider.DocumentsContract.getDocumentId(source)
                return android.provider.DocumentsContract.buildDocumentUri(source.authority, id).toString()
            }
        }
        return source.toString()
    }

    private fun requestDrawing(uri: Uri, name: String? = null, refresh: Boolean = false,
                               accepted: () -> Unit = {}, cancelled: () -> Unit = {}) {
        if (busy || saving || choice != null) { cancelled(); return }
        val key = documentKey(uri)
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
        pruneTabs()
        if (!selected) return
        val next = tabs.current
        if (next == null) closeDrawing()
        else startDocument(Uri.parse(next.source),next.name,false,existingTab=next.key)
    }

    private fun documentReady() {
        val target = lastUri ?: return
        val source = currentOriginal?.let(Uri::fromFile) ?: target
        val tab = DocumentTab(documentKey(target), source.toString(), filename)
        session = session.presented(tab, quietReload)
        pruneTabs()
    }
    private val drawingOrigins by lazy { getSharedPreferences("drawing-origins", MODE_PRIVATE) }
    private val requests = DrawingRequests()
    private val serial get() = requests.serial
    private var started = 0L
    private var lastReport = JSONObject()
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
        refreshLocalFiles()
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
                        onClearRecent = {
                            worker.execute {
                                runCatching { recentDrawings.clearHistory() }
                                    .onSuccess { main.post { recentFiles = recentDrawings.list() } }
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
                            if (source == null) done(Result.failure(IllegalStateException("DWG açılamadı.")))
                            else listCatalog(drawings = true, tables = true, parse = { json, _, _, _ ->
                                coordinateCatalog(json, source)
                            }, done = done)
                        },
                        onPenSave = { source, strokes, done ->
                            val writes = runCatching {
                                require(source == draftBinding)
                                penWrites(source, strokes)
                            }.getOrNull()
                            if (writes.isNullOrEmpty()) done(photoLabel("Kalem çizimi doğrulanamadı.", "Could not verify pen strokes."))
                            else persistMarkup(writes.first().rect, writes.first().note, writes.first().color,
                                0, false, done, drawing = true, batch = writes)
                        },
                        onCoordinateSave = { table, done ->
                            val payload = runCatching { table.payload(requireNotNull(draftBinding)) }.getOrNull()
                            if (payload == null) done("Koordinatlar doğrulanamadı.")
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
            session = DrawingSession(tabs = DocumentTabs.restore(savedInstanceState.getString("documentTabs")))
            savedInstanceState.getString("documentUri")?.let {
                startDocument(Uri.parse(it), tabs.current?.name, false)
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
                    drawing?.hideTabFrame()
                    rendererFailed = true
                    busy = false
                    finishMarkupPreview()
                },
                { rendered ->
                    if (rendered === scene) rendererFailed = false
                    if (
                        rendered === scene &&
                            !lastReport.optBoolean("preview", false)
                    ) {
                        drawing?.hideTabFrame()
                        documentReady()
                        busy = false
                        if (!quietReload) viewerRequest++
                        finishMarkupPreview()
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
                    else Uri.fromFile(recentDrawings.remember(name, source).file)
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

    private fun refreshLocalFiles() {
        worker.execute {
            val files = localDrawings.list()
            val recent = recentDrawings.list()
            main.post {
                savedFiles = files
                recentFiles = recent
            }
        }
    }

    private fun ramNotice() = if (AppLanguage.code == "tr")
        "Depolama alanı yetersiz. Çizim bellekte açıldı. Kalıcı kopya oluşturulmadı."
    else "Low storage. Drawing opened in memory. No permanent copy was saved."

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
        tabCache.clear()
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
            delete, drawing, batch, saveBinding, submittedDrafts)
        DrawingSaveCoordinator.save(applicationContext, request).whenComplete { result, problem ->
            main.post {
                if (!isDestroyed) {
                    if (problem != null) {
                        saving = false
                        done(problem.message ?: "Kayıt doğrulanamadı. Orijinal dosya korundu.")
                    } else {
                        refreshLocalFiles()
                        if (id == serial) {
                            session = session.copy(
                                binding = saveBinding?.copy(uri = result.target.toString(), revision = result.hash)
                            )
                            currentOriginal = result.source
                            lastUri = result.target
                        }
                        if (submittedDrafts.isNotEmpty()) {
                            if (id == serial) markupRefreshPending = true
                            saving = false
                            done(null)
                        } else if (id == serial) {
                            markupPresented = { saving = false; done(null) }
                            open(result.target, false, name, quiet = true)
                        } else { saving = false; done(null) }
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
                    if (tables) writer.coordinates(folder, callback)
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
                     ramRetry: Boolean = false, refreshCloud: Boolean = false, fallback: File? = null) {
        val origin = drawingOrigins.getString(uri.toString(), null)?.let(Uri::parse)
        val localOrigin =
            origin
                ?.takeIf { it.scheme == "file" }
                ?.path
                ?.let(::File)
                ?.let {
                    it.isFile &&
                        it.canonicalFile
                            .toPath()
                            .startsWith(File(filesDir, "drawings").canonicalFile.toPath())
                } == true
        if (
            origin != null &&
                origin != uri &&
                (localOrigin || DrawingSync(applicationContext).linked(origin))
        ) {
            lastUri = origin
            open(origin, force, sourceName, quiet, ramRetry, refreshCloud,
                uri.path?.takeIf { uri.scheme == "file" }?.let(::File) ?: fallback)
            return
        }
        DrawingSaveCoordinator.pending?.let { transaction ->
            if (busy) return
            busy = true
            status = "Devam eden kayıt tamamlanıyor…"
            transaction.whenComplete { _, _ -> main.post {
                if (!isDestroyed) { busy = false; open(uri, force, sourceName, quiet, ramRetry, refreshCloud, fallback) }
            } }
            return
        }
        DrawingSync.activeUri = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
        if (busy) return
        rememberViewport()
        val savedViewport =
            viewportPrefs
                .getString(drawingOrigins.getString(uri.toString(), null) ?: uri.toString(), null)
                ?.let { runCatching { org.json.JSONArray(it) }.getOrNull() }
        viewportUri = uri
        quietReload = quiet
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
            if (session.keepPreviousFrame && !ramRetry) {
                scene?.let(tabCache::entry)?.let { drawing?.rememberTabFrame(it) }
            }
            scene = null
            snapIndex = null
            currentOriginal = null
            drawing?.clear(keepFrame = switchingTo != null)
        }
        localMessage = ""
        val timedOut = Runnable {
            if (id == serial && busy) {
                drawing?.hideTabFrame()
                requests.cancel()
                releaseDecoder()
                busy = false
                finishMarkupPreview()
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
            open(uri, force, sourceName, quiet, ramRetry = true, fallback = fallback)
            return true
        }
        val retainedSource = switchingTo?.takeIf { !force && !ramRetry && !refreshCloud && !quiet }
            ?.let { key -> tabs.items.firstOrNull { it.key == key } }
            ?.let { Uri.parse(it.source) }?.takeIf { it.scheme == "file" }?.path?.let(::File)
        fun publish(data: RenderScene, snaps: SnapIndex, json: JSONObject, original: File?,
                    saveTarget: Uri, originalHash: String, early: VulkanScene?, cached: Boolean,
                    retained: TabScene? = null) {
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
                if (retained != null && restore != null && drawing?.showTabFrame(retained.frame) == true) {
                    json.put("tabPreviewMs",SystemClock.elapsedRealtime()-started)
                }
                drawing?.scene(data, true, restore, early)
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
                if (retainedSource != null && uri.scheme == "file") {
                    val target = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
                    val hot = tabCache.get(retainedSource, target, tabBudget())
                    if (hot != null && id == serial) {
                        val report = JSONObject(hot.report).put("memoryTab",true)
                        publish(hot.scene, hot.snaps, report, hot.original, Uri.parse(hot.target),
                            hot.revision, hot.packet, true, hot)
                        return@execute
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
                var available = noBackupFilesDir.usableSpace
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
                val hint = if (ramRetry) null else
                    SceneCache.candidateKey(File(filesDir, "recent-drawings"), aliases + listOfNotNull(originalFile), sizeHint)
                // Recheck usable space before moving all reader spill files into RAM.
                if (!quiet && !ramRetry && id == serial && SceneCache.needsRam(available, sizeHint)) {
                    try {
                        val cache = SceneCache.workspace(noBackupFilesDir, "dwg-v63-coordinate-slots")
                        SceneCache.retireVersions(cache.parentFile!!, cache)
                        SceneCache.reclaimForOpen(cache, hint ?: "-", SceneCache.workspaceBytes(sizeHint))
                        available = noBackupFilesDir.usableSpace
                    } catch (_: java.io.IOException) {
                        // The bounded volatile path still works on a full volume.
                    }
                }
                val ram = if (ramRetry || SceneCache.needsRam(available, sizeHint)) RamScene() else null
                owned = ram
                val root = if (ram != null) {
                    val info = android.app.ActivityManager.MemoryInfo()
                    val am = getSystemService(android.app.ActivityManager::class.java)
                    am.getMemoryInfo(info)
                    val allowance = DecoderMemory.budgetMb(info.totalMem, info.availMem, info.threshold,
                        0L, 0L, am.isLowRamDevice)
                    val inputBytes = sizeHint.takeIf { it in 1..128L * 1024 * 1024 } ?: (128L * 1024 * 1024)
                    if (info.lowMemory || allowance * 1048576L < inputBytes + 64L * 1048576)
                        throw SceneMemoryException()
                    android.util.Log.i("OccRam", "volatile=true freeBytes=$available")
                    File(noBackupFilesDir, "volatile-$id")
                } else {
                    val root = SceneCache.workspace(noBackupFilesDir, "dwg-v63-coordinate-slots")
                    SceneCache.retireVersions(root.parentFile!!, root)
                    root
                        .listFiles()
                        ?.filter {
                            it.name.startsWith("input-") ||
                                it.name.endsWith(".raw") ||
                                it.name.endsWith(".visible") ||
                                it.name.endsWith(".visiblefill") ||
                                it.name.endsWith(".phase") ||
                                it.name.endsWith(".part") ||
                                it.name.endsWith(".coarse") ||
                                it.name.endsWith(".fine")
                        }
                        ?.forEach { it.delete() }
                    root
                }
                fun verify(dir: SceneDirectory, speculative: Boolean) = verifier.submit<Pair<JSONObject?, Long>> {
                    val begin = SystemClock.elapsedRealtime()
                    val value = dir.read { id == serial && !(speculative && skipEarly.get()) }?.let { raw ->
                        try {
                            JSONObject(raw).takeIf { SceneCache.validReport(it::opt) }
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
                            if (id != serial) throw java.util.concurrent.CancellationException()
                            val n = src.read(buf)
                            if (n < 0) break
                            size += n
                            if (size > 128L * 1024 * 1024)
                                error("Bu prototipte dosya sınırı 128 MB")
                            hash.update(buf, 0, n)
                            dst.write(buf, 0, n)
                        }
                    }
                }
                if (id != serial) throw java.util.concurrent.CancellationException()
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
                val output = File(root, "$key.scene")
                val directory = SceneDirectory(root, key)
                // Never accept a speculative result based on URI, size or name.
                val verification = when {
                    force || ram != null -> null
                    else -> SceneCache.verifiedTask(candidate, key, early) {
                        skipEarly.set(true)
                        verify(directory, false)
                    }
                }
                if (id != serial) throw java.util.concurrent.CancellationException()
                val am = getSystemService(android.app.ActivityManager::class.java)
                fun loadScene(memory: android.app.ActivityManager.MemoryInfo) =
                    RenderScene.read(
                        File(output.path + ".tiles"),
                        DecoderMemory.sceneBytes(
                            memory.totalMem, memory.availMem, memory.threshold, am.isLowRamDevice,
                        ),
                        NativeEngine::coolMapping,
                        ramSource,
                    )
                // Queue behind the content-verified record. Only map immutable sections
                // while the serial worker checks the recent copy and save destination.
                val prefetch = if (verification != null && !quiet && !am.isLowRamDevice &&
                    Runtime.getRuntime().availableProcessors() >= 4
                ) SceneCache.prefetchVerified(verifier, candidate, key, verification, { id == serial }) {
                    val info = android.app.ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    if (info.lowMemory || info.availMem - info.threshold < 256L * 1024 * 1024) null
                    else loadScene(info)
                } else null
                fun rememberSource(): Pair<File?, Uri> {
                    if (ram != null) return null to uri
                    val durable =
                        recentDrawings.rememberVersion(
                            name,
                            input,
                            originalHash,
                            aliases + listOfNotNull(originalFile),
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
                            localDrawings.saveVerified(name, input, originalHash).drawing
                        else null
                    val saveTarget =
                        imported?.let { Uri.fromFile(it.file) }
                            ?: DrawingSaveOrigin.target(uri, priorOrigin, durable.file, cacheDir)
                    imported?.let { CadTextGlyphs.copySidecar(input, it.file) }
                    val recentUri = Uri.fromFile(durable.file).toString()
                    drawingOrigins
                        .edit()
                        .putString(recentUri, saveTarget.toString())
                        .putString(uri.toString(), saveTarget.toString())
                        .putString(priorOrigin, saveTarget.toString())
                        .apply()
                    main.post {
                        recentFiles = recentDrawings.list()
                        if (imported != null) refreshLocalFiles()
                    }

                    SceneCache.makeRoom(
                        root, key,
                        requiredFree = maxOf(512L * 1024 * 1024, size * 24),
                        budget = 1024L * 1024 * 1024,
                    )
                    return durable.file to saveTarget
                }
                val (original, saveTarget) = try {
                    rememberSource()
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
                    tabCache.put(value, directory, localTarget, tabBudget())
                }
                fun display(json: JSONObject, cached: Boolean): SnapIndex {
                    val memory = android.app.ActivityManager.MemoryInfo()
                    am.getMemoryInfo(memory)
                    require(!memory.lowMemory) { "Görüntü için yeterli boş RAM yok." }
                    main.post {
                        if (id == serial)
                            status =
                                if (cached) "Kaydedilmiş görüntü okunuyor…"
                                else "Görüntü ekrana yükleniyor…"
                    }
                    // The isolated decoder releases its process after delivering the final result.
                    // Recheck briefly instead of rejecting the scene against that transient
                    // overlap.
                    fun readScene(): RenderScene {
                        val deadline = SystemClock.elapsedRealtime() + 2000
                        while (true) {
                            am.getMemoryInfo(memory)
                            try {
                                if (cached && mapped != null) {
                                    val budget = DecoderMemory.sceneBytes(
                                        memory.totalMem, memory.availMem, memory.threshold, am.isLowRamDevice,
                                    )
                                    if (memory.lowMemory || budget < RenderScene.MIN_SCENE_BYTES) throw SceneMemoryException()
                                    return mapped
                                }
                                return loadScene(memory)
                            } catch (e: SceneMemoryException) {
                                if (SystemClock.elapsedRealtime() >= deadline) throw e
                                Thread.sleep(100)
                            }
                        }
                    }
                    val sceneStart = SystemClock.elapsedRealtime()
                    val data = readScene().also { it.markupSlots = json.optJSONObject("markupSlots") }
                    val sceneReady = SystemClock.elapsedRealtime()
                    if (ram == null) {
                        SceneCache.touch(root, key)
                    }
                    val packed = if (cached) directory.readTree() else null
                    val points = File(output.path + ".snap")
                    val parallelWork = !am.isLowRamDevice &&
                        Runtime.getRuntime().availableProcessors() >= 4 &&
                        memory.availMem - memory.threshold >= 256L * 1024 * 1024 &&
                        (ram?.size(points) ?: points.length()) >= 1024 * 1024
                    val parallelSnap = !cached && parallelWork
                    val gpuBudget = DecoderMemory.gpuBytes(memory.totalMem, memory.availMem, memory.threshold)
                    val packing = if (parallelWork && !quiet && gpuBudget >= 256L * 1024 * 1024)
                        VulkanScene.startPacking(data, gpuBudget) { id == serial } else null
                    val snaps: SnapIndex
                    val treeHit: Boolean
                    val treeMs: Long
                    try {
                        if (parallelSnap) {
                            val treeStart = SystemClock.elapsedRealtime()
                            var elapsed = 0L
                            snaps = SnapIndex.buildParallel(points, ramSource, data, verifier) {
                                elapsed = SystemClock.elapsedRealtime() - treeStart
                            }
                            treeHit = false
                            treeMs = elapsed
                        } else {
                            snaps = SnapIndex.read(points, packed, ramSource)
                            val treeStart = SystemClock.elapsedRealtime()
                            treeHit = snaps.attach(data, packed?.takeIf { snaps.gridHit && it.hasRemaining() })
                            treeMs = SystemClock.elapsedRealtime() - treeStart
                        }
                    } catch (failure: Throwable) {
                        packing?.handle { _, _ -> Unit }?.join()
                        throw failure
                    }
                    val snapReady = SystemClock.elapsedRealtime()
                    val early = packing?.join()
                    // Leave off-screen file pages on disk; the GPU cache loads visible ranges.
                    json
                        .put("ramOnly", ram != null)
                        .put("cacheHit", cached)
                        .put("gridHit", snaps.gridHit)
                        .put("treeHit", treeHit)
                        .put("parallelSnap", parallelSnap)
                        .put("treeMs", treeMs)
                        .put("verificationMs", verified?.second ?: 0L)
                        .put("verificationWaitMs", verificationWaitMs)
                        .put("earlyVerification", candidate == key)
                        .put("copyHashMs", copyMs)
                        .put("mapWaitMs", mapWaitMs)
                        .put("prefetched", mapped != null)
                        .put("sceneReadMs", sceneReady - sceneStart)
                        .put("snapIndexMs", snapReady - sceneReady)
                        .put("packWaitMs", SystemClock.elapsedRealtime() - snapReady)
                        .put("sourceBytes", size)
                        .put("device", Build.MANUFACTURER + " " + Build.MODEL)
                        .put("android", Build.VERSION.RELEASE)
                        .put(
                            "engine",
                            "LibreDWG 0.14 + OpenCadCloud patched source; direct-reader subset v3 text, fills and colors",
                        )
                    if (original != null && ram == null && id == serial) {
                        val value = TabScene(data,snaps,json.toString(),original,saveTarget.toString(),originalHash,early)
                        if (cached) retainScene(value) else pendingScene = value
                    }
                    publish(data, snaps, json, original, saveTarget, originalHash, early, cached)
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
                    val broker = DecodeFileBroker(this@MainActivity, input, output, ram)
                    val receiver =
                        object : ResultReceiver(main) {
                            override fun onReceiveResult(code: Int, b: Bundle?) {
                                if (id != serial) return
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
                                    if (failed && ram == null) directory.discardIncomplete()
                                }
                                if (!failed) volatileJob = null
                                releaseDecoder()
                                if (failed) {
                                    if (ram == null && retryStorage(null, exhausted)) return
                                    main.removeCallbacks(timedOut)
                                    busy = false
                                    finishMarkupPreview()
                                    status = b?.getString("error") ?: "Motor hatası"
                                    return
                                }
                                worker.execute {
                                    try {
                                        val json = JSONObject(b!!.getString("json")!!)
                                        if (json.has("error")) error(json.getString("error"))
                                        if (id != serial) return@execute
                                        val metadata = json.takeIf { SceneCache.validReport(it::opt) }?.toString()
                                        val snaps = display(json, false)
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
                                                finishMarkupPreview()
                                                if (ram == null && retryStorage(e)) return@post
                                                status = e.message ?: "Sahne hatası"
                                            }
                                        }
                                        if (ram == null) {
                                            directory.invalidate()
                                            directory.discardIncomplete()
                                        }
                                    } finally {
                                        ram?.close()
                                    }
                                }
                            }
                        }
                    main.post {
                        if (id == serial) {
                            volatileJob = ram
                            val service = Intent(this, DecodeService::class.java)
                            decoderRequest =
                                Bundle().apply {
                                    putString("input", input.path)
                                    putString("output", output.path)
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
                                finishMarkupPreview()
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
                        finishMarkupPreview()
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
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) tabCache.clear()
    }

    override fun onDestroy() {
        tabCache.clear()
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
