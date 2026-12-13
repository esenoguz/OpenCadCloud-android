package com.opencadcloud.bench

import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                    serial++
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
    private var currentOriginal: File? = null
    private var saving by mutableStateOf(false)
    private var recentFiles by mutableStateOf(emptyList<LocalDrawing>())
    private val recentDrawings by lazy { RecentDrawings(File(filesDir, "recent-drawings")) }
    private var savedFiles by mutableStateOf(emptyList<LocalDrawing>())
    private var localMessage by mutableStateOf("")
    private val localDrawings by lazy { LocalDrawings(File(filesDir, "drawings")) }
    private var draftBinding by mutableStateOf<DraftBinding?>(null)
    private var lastUri: Uri? = null
    private val drawingOrigins by lazy { getSharedPreferences("drawing-origins", MODE_PRIVATE) }
    @Volatile private var serial = 0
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
                lastUri = u
                open(u, false)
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
            var light by remember { mutableStateOf(preferences.getBoolean("light", false)) }
            SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                    .apply {
                        isAppearanceLightStatusBars = light
                        isAppearanceLightNavigationBars = light
                    }
            }

            MaterialTheme(
                colorScheme = appColors(light),
                shapes =
                    Shapes(
                        extraSmall = RoundedCornerShape(13.dp),
                        small = RoundedCornerShape(13.dp),
                        medium = RoundedCornerShape(17.dp),
                        large = RoundedCornerShape(24.dp),
                        extraLarge = RoundedCornerShape(28.dp),
                    ),
                typography =
                    Typography(
                        bodyLarge =
                            androidx.compose.ui.text.TextStyle(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            ),
                        bodyMedium =
                            androidx.compose.ui.text.TextStyle(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            ),
                        bodySmall =
                            androidx.compose.ui.text.TextStyle(
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            ),
                        labelLarge =
                            androidx.compose.ui.text.TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
                    ),
            ) {
                LocalizedUi { AdaptiveAppLayout {
                    PocketUi(
                        filename,
                        status,
                        busy,
                        quietReload = quietReload,
                        scene != null,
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
                                    val format =
                                        mapOf(
                                            "AC1018" to "2004",
                                            "AC1021" to "2007",
                                            "AC1024" to "2010",
                                            "AC1027" to "2013",
                                            "AC1032" to "2018",
                                        )[signature] ?: signature
                                    listOf(
                                        "Dosya adı" to name,
                                        "Konum" to uri.toString(),
                                        "Dosya türü" to "DWG",
                                        "DWG sürümü" to "$format ($signature)",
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
                        onQueueCloud = { destination ->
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
                                    }
                                }
                        },
                        onDraftSave = { command, done -> saveDraft(command, done) },
                        onDraftList = { done -> listDrafts(done) },
                        onMarkupSave = { a, b, note, color, done ->
                            saveMarkup(a, b, note, color, done)
                        },
                        onMarkupBatchSave = { drafts, done ->
                            val writes =
                                drafts.mapNotNull { draft ->
                                    markupRect(draft.start, draft.end)?.let {
                                        MarkupWrite(it, draft.note, draft.color)
                                    }
                                }
                            if (writes.isEmpty() || writes.size != drafts.size)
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
                        onCloseDrawing = { closeDrawing() },
                        onLocalOpen = { f ->
                            lastUri = Uri.fromFile(f.file)
                            open(lastUri!!, false, f.name)
                        },
                        modelScale = modelScale,
                        unitCode = drawingUnit,
                        light = light,
                        onTheme = {
                            light = it
                            preferences.edit().putBoolean("light", it).apply()
                            drawing?.setLight(it)
                        },
                        createView = {
                            DrawingView(
                                    this@MainActivity,
                                    { error ->
                                        android.util.Log.e("OpenCadCloudRenderer", "Vulkan failure", error)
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
                                            busy = false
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
                        },
                        onDocumentOpen = { uri, name ->
                            lastUri = uri
                            open(uri, false, name)
                        },
                        onOpen = { picker.launch(arrayOf("*/*")) },
                        onReport = { details = true },
                        onCloudOpen = { file, name ->
                            lastUri = file
                            open(file, false, name)
                        },
                    )
                    if (rendererFailed)
                        AlertDialog(
                            onDismissRequest = {},
                            title = { Text("Vulkan 1.1+") },
                            text = { Text(getString(R.string.vulkan_render_failed)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    drawing?.retry()
                                }) { Text(ui("Yeniden dene")) }
                            },
                            dismissButton = {
                                TextButton(enabled = !saving, onClick = {
                                    rendererFailed = false
                                    closeDrawing()
                                }) { Text(ui("Kapat")) }
                            },
                        )
                    if (details)
                        AlertDialog(
                            onDismissRequest = { details = false },
                            title = { Text(ui("Motor ölçümleri")) },
                            text = {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    Text(uiMessage(status))
                                    Text(
                                        "\nYazılar sistem fontuyla çizilir. Özel SHX/TTF görünümü, satır stilleri ve bazı CAD nesneleri henüz birebir desteklenmiyor.\n"
                                    )
                                    Text(reportText.ifEmpty { "Henüz ölçüm yok." })
                                    Text("Vulkan 1.1+")
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        startActivity(
                                            Intent.createChooser(
                                                Intent(Intent.ACTION_SEND)
                                                    .setType("text/plain")
                                                    .putExtra(
                                                        Intent.EXTRA_TEXT,
                                                        "$filename\n$reportText\nVulkan 1.1+",
                                                    ),
                                                "Test raporu",
                                            )
                                        )
                                    }
                                ) {
                                    Text(ui("Paylaş"))
                                }
                            },
                            dismissButton = {
                                Row {
                                    TextButton(
                                        onClick = {
                                            details = false
                                            lastUri?.let { open(it, true) }
                                        },
                                        enabled = !busy && lastUri != null,
                                    ) {
                                        Text(ui("Yeniden çözümle"))
                                    }
                                    TextButton(onClick = { details = false }) { Text(ui("Kapat")) }
                                }
                            },
                        )
                }
            }
        }
        }
        // A recreated task resumes its current document, never the stale launch attachment.
        if (savedInstanceState?.containsKey("documentUri") == true) {
            savedInstanceState.getString("documentUri")?.let { openIntentUri(Uri.parse(it)) }
        } else {
            intent?.data?.let { openIntentUri(it) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberViewport()
        // An explicit null records a closed drawing and prevents reopening the launch URI.
        // One-shot attachment grants can expire with the process. The verified internal copy
        // remains readable; drawingOrigins still resolves its original save destination.
        val resumeUri = currentOriginal?.takeIf { it.isFile }?.let(Uri::fromFile) ?: lastUri
        outState.putString("documentUri", resumeUri?.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!supportsVulkan) return
        setIntent(intent)
        intent.data?.let { openIntentUri(it) }
    }

    private fun openIntentUri(uri: Uri) {
        if (uri.scheme == "opencadcloud" && uri.host == "drawing") {
            val target = DrawingShortcuts(this).resolve(uri)
            if (target == null) {
                localMessage =
                    "Kısayolun dosyası bulunamadı. Dosyayı yeniden seçip kısayol oluşturun."
                return
            }
            lastUri = target.first
            open(target.first, false, target.second)
        } else {
            lastUri = uri
            open(uri, false)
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
        serial++
        releaseDecoder()
        drawing?.clear()
        scene = null
        snapIndex = null
        currentOriginal = null
        lastUri = null
        draftBinding = null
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
                            draftBinding = saveBinding?.copy(uri = result.target.toString(), revision = result.hash)
                            currentOriginal = result.source
                            lastUri = result.target
                        }
                        if (batch.isNotEmpty()) {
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

    private fun listDrafts(done: (Result<List<DraftEntry>>) -> Unit) {
        val source = currentOriginal
        if (busy || saving || source == null) {
            done(Result.failure(IllegalStateException("Çizimin hazır olmasını bekleyin.")))
            return
        }
        val ox = lastReport.optDouble("modelOriginX", Double.NaN)
        val oy = lastReport.optDouble("modelOriginY", Double.NaN)
        val scale = modelScale
        if (!ox.isFinite() || !oy.isFinite() || scale <= 0) {
            done(Result.failure(IllegalStateException("Çizimi yeniden açın.")))
            return
        }
        saving = true
        worker.execute {
            val folder =
                File(noBackupFilesDir, "markup-jobs/${java.util.UUID.randomUUID()}").apply { mkdirs() }
            try {
                source.copyTo(File(folder, "input.dwg"))
                main.post {
                    MarkupWriter(applicationContext).drawings(folder) { problem ->
                        worker.execute {
                            val result = runCatching {
                                check(problem == null) { problem!! }
                                val data =
                                    org.json.JSONArray(File(folder, "markups.json").readText())
                                (0 until data.length()).mapNotNull { i ->
                                    val item = data.getJSONObject(i)
                                    val handle = item.getString("handle").toLong(16)
                                    val raw = item.getJSONArray("points")
                                    val pts =
                                        List(raw.length()) { j ->
                                            val a = raw.getJSONArray(j)
                                            MeasurePoint(
                                                (a.getDouble(0) - ox) / scale,
                                                (a.getDouble(1) - oy) / scale,
                                            )
                                        }
                                    val height =
                                        item.getDouble("height").takeIf { it > 0 }?.div(scale)
                                    val command =
                                        DraftCommand(
                                            DraftTool.entries[item.getInt("kind")],
                                            pts,
                                            item.optInt("closed") == 1,
                                            color = item.getInt("color"),
                                            textHeight = height,
                                            handle = handle,
                                        )
                                    if (command.valid()) DraftEntry(handle, command)
                                    else {
                                        android.util.Log.i(
                                            "DrawingEdit",
                                            "Non-editable degenerate entity: ${item.getString("handle")}",
                                        )
                                        null // Selection eligibility only; source and rendered
                                        // geometry are untouched.
                                    }
                                }
                            }
                            folder.deleteRecursively()
                            main.post {
                                saving = false
                                done(result)
                            }
                        }
                    }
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

    private fun listMarkups(done: (Result<List<MarkupEntry>>) -> Unit) {
        val source = currentOriginal
        if (busy || saving || source == null) {
            done(Result.failure(IllegalStateException("Çizimin hazır olmasını bekleyin.")))
            return
        }
        saving = true
        worker.execute {
            val folder =
                File(noBackupFilesDir, "markup-jobs/${java.util.UUID.randomUUID()}").apply { mkdirs() }
            try {
                val copy = source.copyTo(File(folder, "input.dwg"))
                val independent = BuildConfig.DEBUG && BuildConfig.INDEPENDENT_ANNOTATIONS &&
                    copy.inputStream().use { input ->
                        val signature = ByteArray(6)
                        input.read(signature) == 6 && String(signature, Charsets.US_ASCII) == "AC1018"
                    }
                val sourceSize = copy.length()
                if (independent) require(sourceSize in 1..128L * 1024 * 1024) {
                    "Açıklama listesi için dosya boyutu sınırı aşıldı."
                }
                val sourceHash = if (independent)
                    CadTextGlyphs.sha256(copy).chunked(2).map { it.toInt(16).toByte() }.toByteArray() else null
                main.post {
                    val writer = MarkupWriter(applicationContext)
                    val list: ((String?) -> Unit) -> Unit = { callback ->
                        if (sourceHash != null) writer.listIndependent(folder, sourceSize, sourceHash, callback)
                        else writer.list(folder, callback)
                    }
                    list { problem ->
                        worker.execute {
                            val result = runCatching {
                                check(problem == null) { problem!! }
                                val entries =
                                    org.json.JSONArray(File(folder, "markups.json").readText())
                                List(entries.length()) { i ->
                                    entries.getJSONObject(i).let {
                                        val rect = it.getJSONArray("rect")
                                        val r = List(4) { i -> rect.getDouble(i) }
                                        val ox = lastReport.optDouble("modelOriginX", Double.NaN)
                                        val oy = lastReport.optDouble("modelOriginY", Double.NaN)
                                        val bounds =
                                            if (ox.isFinite() && oy.isFinite() && modelScale > 0)
                                                MeasurePoint(
                                                    (r[0] - ox) / modelScale,
                                                    (r[1] - oy) / modelScale,
                                                ) to
                                                    MeasurePoint(
                                                        (r[0] + r[2] - ox) / modelScale,
                                                        (r[1] + r[3] - oy) / modelScale,
                                                    )
                                            else null
                                        MarkupEntry(
                                            it.getString("handle"),
                                            markupPlainText(it.getString("note")),
                                            r,
                                            bounds,
                                            it.optInt("color", 1),
                                            it.optLong("createdAt", 0),
                                        )
                                    }
                                }
                            }
                            folder.deleteRecursively()
                            main.post {
                                saving = false
                                done(result)
                            }
                        }
                    }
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
                            startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND)
                                        .setType("text/plain")
                                        .putExtra(Intent.EXTRA_TEXT, link)
                                        .putExtra(Intent.EXTRA_SUBJECT, name),
                                    "Link paylaş",
                                )
                            )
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
                // A separate snapshot survives switching drawings while another app reads it.
                val copy =
                    LocalDrawings(File(cacheDir, "shared-drawings"))
                        .save(name) { source.inputStream() }
                        .drawing
                        .file
                val uri =
                    androidx.core.content.FileProvider.getUriForFile(
                        this,
                        "$packageName.files",
                        copy,
                    )
                main.post {
                    try {
                        val send =
                            Intent(Intent.ACTION_SEND)
                                .setType("application/acad")
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        send.clipData = android.content.ClipData.newUri(contentResolver, name, uri)
                        startActivity(Intent.createChooser(send, "DWG paylaş"))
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
                     ramRetry: Boolean = false) {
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
            open(origin, force, sourceName, quiet, ramRetry)
            return
        }
        DrawingSaveCoordinator.pending?.let { transaction ->
            if (busy) return
            busy = true
            status = "Devam eden kayıt tamamlanıyor…"
            transaction.whenComplete { _, _ -> main.post {
                if (!isDestroyed) { busy = false; open(uri, force, sourceName, quiet, ramRetry) }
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
        val id = ++serial
        started = SystemClock.elapsedRealtime()
        busy = true
        filename = sourceName ?: uri.lastPathSegment ?: "DWG"
        status = "Dosya hazırlanıyor…"
        metrics = ""
        rendererFailed = false
        if (!quiet) {
            scene = null
            snapIndex = null
            currentOriginal = null
            drawing?.clear()
        }
        localMessage = ""
        val timedOut = Runnable {
            if (id == serial && busy) {
                serial++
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
            open(uri, force, sourceName, quiet, ramRetry = true)
            return true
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
                val name =
                    sourceName
                        ?: if (uri.scheme == "file") File(uri.path!!).name
                        else
                            contentResolver
                                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else "drawing.dwg" }
                                ?: "drawing.dwg"
                if (!name.endsWith(".dwg", true)) error("Yalnızca DWG dosyaları açılabilir")
                val available = noBackupFilesDir.usableSpace
                val sizeHint = if (uri.scheme == "file") File(uri.path!!).length() else
                    runCatching {
                        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
                    }.getOrNull() ?: 0L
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
                    val root = SceneCache.workspace(noBackupFilesDir, if (BuildConfig.ACADSHARP_READER) "dwg-v58-acadsharp-preview" else "dwg-v60-stable-faces")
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
                val priorOrigin = drawingOrigins.getString(uri.toString(), null) ?: uri.toString()
                val aliases = if (ram != null) emptyList() else
                    drawingOrigins.all
                        .filterValues { it == priorOrigin }
                        .keys
                        .mapNotNull {
                            Uri.parse(it).takeIf { u -> u.scheme == "file" }?.path?.let(::File)
                        }
                val originalFile =
                    Uri.parse(priorOrigin).takeIf { it.scheme == "file" }?.path?.let(::File)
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
                val candidate = if (force || ram != null) null else
                    SceneCache.candidateKey(File(filesDir, "recent-drawings"), aliases + listOfNotNull(originalFile), sizeHint)
                val early = candidate?.let { verify(SceneDirectory(root, it), true) }
                val input = if (ram != null) File(root, "input-$id.dwg")
                    else File.createTempFile("input-", ".dwg", root).also { stagedInput = it }
                val ramSource = ram?.let { SceneInput(it::input) }
                val hash = MessageDigest.getInstance("SHA-256")
                var size = 0L
                contentResolver.openInputStream(uri)!!.use { src ->
                    (ram?.output(input) ?: input.outputStream()).use { dst ->
                        val buf = ByteArray(256 * 1024)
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
                val originalHash = hash.digest().joinToString("") { "%02x".format(it) }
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
                val key = hash.digest().joinToString("") { "%02x".format(it) }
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
                        if (BuildConfig.ACADSHARP_READER) ACadSharpNative::coolMapping else NativeEngine::coolMapping,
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

                    SceneCache.trim(root, key, 1024L * 1024 * 1024)
                    SceneCache.makeRoom(root, key, maxOf(512L * 1024 * 1024, size * 24))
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
                    val data = readScene()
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
                            if (BuildConfig.ACADSHARP_READER) "ACadSharp preview + existing OpenCadCloud renderer" else "LibreDWG 0.14 + OpenCadCloud patched source; direct-reader subset v3 text, fills and colors",
                        )
                    main.post {
                        if (id != serial) return@post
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
                        draftBinding = if (ram != null) null else DraftBinding(saveTarget.toString(), originalHash,
                            "${json.optDouble("modelOriginX")}:${json.optDouble("modelOriginY")}:$modelScale")
                        currentOriginal = original
                        if (ram != null) localMessage = ramNotice()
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
                        drawing?.scene(data, true, restore, early)
                    }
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

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == android.view.KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.dispatchKeyEvent(event)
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

    override fun onDestroy() {
        DrawingSync.activeUri = null
        serial++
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
