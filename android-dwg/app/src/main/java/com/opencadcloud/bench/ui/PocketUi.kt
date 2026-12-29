package com.opencadcloud.bench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Keep display lists alive across empty-home transitions. Alpha alone would still allow taps.
@Composable
private fun BoxScope.RetainedPanel(
    visible: () -> Boolean,
    retain: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!retain) {
        content()
        return
    }
    Box(
        Modifier.fillMaxSize().focusProperties { canFocus = visible() }.graphicsLayer {
            val shown = visible()
            translationX = if (shown) 0f else size.width * 2f
            alpha = if (shown) 1f else 0f
        },
        content = content,
    )
}

internal fun editorParent(shortcut: DraftTool?): String = when (shortcut) {
    DraftTool.LINEAR, DraftTool.ALIGNED -> "measure"
    else -> ""
}

@Composable
private fun NavigationBackHandler(enabled: () -> Boolean, onBack: () -> Unit) {
    BackHandler(enabled(), onBack)
}

@Composable
private fun BoxScope.DockPanels(
    page: String,
    retain: Boolean,
    menuVisible: () -> Boolean,
    content: @Composable BoxScope.(String) -> Unit,
) {
    if (retain) {
        RetainedPanel({ !menuVisible() }) { content("viewer") }
        RetainedPanel(menuVisible) { content("hub") }
    } else {
        content(page)
    }
}

@Composable
internal fun PocketUi(
    filename: String,
    status: String,
    busy: Boolean,
    openingKey: String?,
    controls: ViewerControls,
    loaded: Boolean,
    draftBinding: DraftBinding?,
    ramPinBinding: DraftBinding?,
    savedRamBinding: DraftBinding?,
    ramLocalCopy: Boolean,
    recentFiles: List<LocalDrawing>,
    accuracy: DrawingAccuracy,
    onRefreshLibrary: () -> Unit,
    onClearRecent: () -> Unit,
    savedFiles: List<LocalDrawing>,
    saving: Boolean,
    localMessage: String,
    onMessageConsumed: () -> Unit,
    onFileInfo: ((Result<List<Pair<String, String>>>) -> Unit) -> Unit,
    onSaveLocal: () -> Unit,
    layers: List<DwgLayer>,
    visibility: LayerVisibility,
    onLayers: (LayerVisibility) -> Unit,
    onLayerPanelOpen: () -> Unit,
    onLayerPreview: (LayerVisibility) -> Unit,
    onQueueCloud: (UploadChoice, CloudDestination, (Result<Unit>) -> Unit) -> Unit,
    onCloudDestination: (Long, (Result<UploadChoice>) -> Unit) -> Unit,
    onShareLocal: () -> Unit,
    onShareLink: () -> Unit,
    onPinShortcut: () -> Unit,
    onPinOpen: (android.net.Uri, String, () -> Unit, () -> Unit) -> Unit,
    onLocalOpen: (LocalDrawing) -> Unit,
    light: Boolean,
    onTheme: (Boolean) -> Unit,
    onDocumentOpen: (android.net.Uri, String) -> Unit,
    onOpen: () -> Unit,
    onReport: () -> Unit,
    onCloudOpen: (android.net.Uri, String) -> Unit,
    onCoordinateList: ((Result<List<CoordinateTable>>) -> Unit) -> Unit,
    onPenList: (DraftBinding, Set<Long>, (Result<PenCatalog>) -> Unit) -> Unit,
    onPenSave: (DraftBinding, PenEdits, List<SavedPen>, (String?) -> Unit) -> Unit,
    onCoordinateSave: (CoordinateTable, (String?) -> Unit) -> Unit,
    onDraftSave: (DraftCommand, String?, (String?) -> Unit) -> Unit,
    onDraftList: ((Result<List<DraftEntry>>) -> Unit) -> Unit,
    onMarkupSave: (MeasurePoint, MeasurePoint, String, Int, (String?) -> Unit) -> Unit,
    onMarkupBatchSave: (List<MarkupDraft>, (String?) -> Unit) -> Unit,
    onMarkupClose: () -> Unit,
    onMarkupList: ((Result<List<MarkupEntry>>) -> Unit) -> Unit,
    onMarkupChange:
        (MarkupEntry, MeasurePoint?, MeasurePoint?, String, Int, Boolean, (String?) -> Unit) -> Unit,
) {
    val Ink = MaterialTheme.colorScheme.onBackground
    val Accent = MaterialTheme.colorScheme.primary
    val Base = MaterialTheme.colorScheme.background
    val Muted = MaterialTheme.colorScheme.onSurfaceVariant
    val Edge = MaterialTheme.colorScheme.outline
    val viewerRequest = controls.viewerRequest
    val switchingTab = controls.switchingTab
    val quietReload = controls.quietReload
    val modelScale = controls.modelScale
    val unitCode = controls.unitCode
    val tabs = controls.tabs
    var viewer by remember { mutableStateOf<DrawingView?>(null) }
    var tabsExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(tabs.shown) { if (!tabs.shown) tabsExpanded = false }
    var route by rememberSaveable { mutableStateOf("viewer") }
    // Once visited, switch the two empty-home panels through layer properties, not screen composition.
    val canRetain = !loaded && !busy && recentFiles.isEmpty() && status == "DWG seçerek başlayın"
    val basePage by remember(canRetain) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (canRetain && route == "hub") "viewer" else route
        }
    }
    var history by rememberSaveable { mutableStateOf(listOf<String>()) }
    val layout = LocalAppLayout.current
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val filesLocation = rememberFilesLocation()
    val linkedFolders = rememberLinkedFolders { filesLocation.folders = emptyList() }
    val libraryPrefs = remember { context.getSharedPreferences("browser-scroll", android.content.Context.MODE_PRIVATE) }
    var libraryTab by rememberSaveable {
        mutableStateOf(LibraryTab.entries.firstOrNull { it.name == libraryPrefs.getString("last-tab", null) }
            ?: LibraryTab.RECENT)
    }
    val localTab = if (libraryTab == LibraryTab.CLOUD) LibraryTab.RECENT else libraryTab

    val gateway = remember {
        GatewayState(
            scope,
            context.cacheDir,
            context.getSharedPreferences("cloud-navigation", android.content.Context.MODE_PRIVATE),
            CloudSessionStore(context.applicationContext),
            context.applicationContext,
        )
    }
    val cloudTab = basePage == "libraryCloud"
    val page = when {
        cloudTab -> if (gateway.user.isEmpty()) "connect" else "cloud"
        basePage == "trackingLogin" -> "connect"
        else -> basePage
    }
    val insideFolder = libraryTab == LibraryTab.FILES &&
        (linkedFolders.path.isNotEmpty() || filesLocation.folders.isNotEmpty())
    val showFolderAction = libraryTab == LibraryTab.FILES && !insideFolder &&
        ((!loaded && !switchingTab) || page == "files")
    val canDraw = loaded && draftBinding != null && !busy && !saving
    val displayedBinding = draftBinding ?: ramPinBinding
    val cloudBinding = draftBinding ?: savedRamBinding

    val uploadGeneration by CloudSessionStore.changes.collectAsState()
    var uploadPicker by remember { mutableStateOf<UploadChoice?>(null) }
    var uploadError by remember { mutableStateOf<String?>(null) }
    var resolvingUpload by remember { mutableStateOf(false) }
    fun queueUpload(choice: UploadChoice, destination: CloudDestination) {
        onQueueCloud(choice, destination) { result ->
            if (choice.expected.current()) result.onFailure {
                uploadError = it.message ?: ui("İşlem tamamlanamadı.")
            }
        }
    }
    val generationAtRender = uploadGeneration
    val onUploadCloud: () -> Unit = {
        if (gateway.client == null) uploadError = ui("Buluta kaydetmek için önce giriş yapın.")
        else if (!resolvingUpload) {
            resolvingUpload = true
            onCloudDestination(generationAtRender) { result ->
                resolvingUpload = false
                result.fold(
                    { choice ->
                        if (choice.linked != null) queueUpload(choice, choice.linked) else uploadPicker = choice
                    },
                    { uploadError = it.message ?: ui("Bulut bağlantısı okunamadı.") },
                )
            }
        }
    }
    uploadPicker?.let { choice ->
        if (choice.expected.generation != uploadGeneration || choice.expected.binding != cloudBinding) {
            SideEffect { if (uploadPicker === choice) uploadPicker = null }
        } else key(choice) {
            CloudDestinationPicker(
                gateway.client, filename,
                onDismiss = { uploadPicker = null },
                onSelect = {
                    if (uploadPicker === choice) {
                        uploadPicker = null
                        queueUpload(choice, it)
                    }
                },
            )
        }
    }
    uploadError?.let { message ->
        AlertDialog(
            onDismissRequest = { uploadError = null },
            title = { Text(ui("Buluta kaydet")) },
            text = { Text(uiMessage(message)) },
            confirmButton = { TextButton(onClick = { uploadError = null }) { Text(ui("Tamam")) } },
        )
    }
    DrawingRecoveryPrompt(onRecovered = onRefreshLibrary, account = gateway.client?.accountId)
    LaunchedEffect(gateway) {
        gateway.restore()
        CloudSessionStore.changes.collectLatest { gateway.checkStoredSession() }
    }
    val pinOwner = gateway.client?.accountId.orEmpty()
    var linkedPin by remember(displayedBinding, draftBinding, savedRamBinding, pinOwner, uploadGeneration) {
        mutableStateOf<Pair<DraftBinding, Map<String, String>>?>(null)
    }
    val pinBinding = linkedPin?.first ?: displayedBinding
    val pinLink = linkedPin?.second.orEmpty()
    fun resolvePin(sync: DrawingSync, pending: Boolean = false): Pair<DraftBinding, Map<String, String>>? {
        if (draftBinding != null) return draftBinding to sync.recordBinding(
            android.net.Uri.parse(draftBinding.uri), draftBinding.revision, includePending = pending
        )
        return ramPinBinding?.let { source ->
            RecordWorkflow.ramPin(source, savedRamBinding, pinOwner) { uri ->
                sync.recordBinding(android.net.Uri.parse(uri))
            }
        }
    }
    LaunchedEffect(loaded, displayedBinding, draftBinding, savedRamBinding, pinOwner, gateway.client,
        gateway.projects, uploadGeneration) {
        val sync = DrawingSync(context.applicationContext)
        DrawingSync.linkChanges.collectLatest {
            linkedPin = if (loaded) withContext(Dispatchers.IO) { resolvePin(sync) } else null
            val destination =
                if (loaded && draftBinding != null)
                    withContext(Dispatchers.IO) {
                        DrawingSync(context.applicationContext)
                            .destination(android.net.Uri.parse(draftBinding.uri))
                    }
                else null
            val project =
                (destination?.project ?: linkedPin?.second?.get("_project"))?.let { id ->
                    gateway.projects.firstOrNull { it.id == id }
                        ?: CloudProject(id, id)
                }
                ?: if (gateway.client != null) CloudProject("personal", ui("Kişisel Alan")) else null
            if (gateway.drawingProject?.id != project?.id) {
                gateway.bindDrawingProject(project)
            }
        }
    }

    LaunchedEffect(page, gateway.user) { if (page == "cloud") gateway.ensureProject() }
    var projectPicker by remember { mutableStateOf(false) }
    if (projectPicker) ProjectPicker(gateway) { projectPicker = false }
    val drawingPrefs = remember {
        context.getSharedPreferences("drawing-display", android.content.Context.MODE_PRIVATE)
    }
    var drawingBackground by remember {
        mutableStateOf(drawingPrefs.getString("background", DEFAULT_DRAWING_BACKGROUND) ?: DEFAULT_DRAWING_BACKGROUND)
    }
    var backgroundDialog by remember { mutableStateOf(false) }
    LaunchedEffect(viewer, drawingBackground) {
        viewer?.setDrawingBackground(
            if (drawingBackground == "theme") null
            else android.graphics.Color.parseColor(drawingBackground)
        )
    }

    var message by remember { mutableStateOf("") }
    var tool by rememberSaveable { mutableStateOf("") }
    val hiddenDraftLayers = remember(layers, visibility) {
        layers.filterNot(visibility::visible).mapTo(mutableSetOf()) { it.id }
    }
    val hiddenLayers = remember(layers, visibility) {
        layers.filterNot(visibility::visible).map { it.name.lowercase() }.toSet()
    }
    if (tool == "layers" && page == "viewer" && loaded && !busy) {
        LaunchedEffect(viewerRequest) { onLayerPanelOpen() }
        LayerDialog(layers, visibility, { tool = "" }, onLayerPreview) {
            tool = ""
            onLayers(it)
        }
    }
    val pen = remember(context) { PenPreferences(context) }
    val ramCoordinates = remember(ramPinBinding) {
        ramPinBinding?.let { RamCoordinates() }
    }
    var editTable by remember(viewerRequest) { mutableStateOf<CoordinateTable?>(null) }
    var tableCache by remember(draftBinding) { mutableStateOf<List<CoordinateTable>?>(null) }
    val tableVisible by rememberUpdatedState<(CoordinateTable) -> Boolean> {
        it.visibleOn(hiddenDraftLayers, hiddenLayers)
    }
    fun tables(done: (List<CoordinateTable>) -> Unit) {
        tableCache?.let { done(it.filter(tableVisible)); return }
        onCoordinateList { result ->
            result.onSuccess { tableCache = it; done(it.filter(tableVisible)) }
                .onFailure { message = it.message.orEmpty() }
        }
    }
    fun visibleMarkups(done: (Result<List<MarkupEntry>>) -> Unit) {
        onMarkupList { result ->
            done(result.map { entries ->
                entries.filter { entry ->
                    entry.layerHandle?.let { return@filter it !in hiddenDraftLayers }
                    val layer = if (entry.mtext) "opencadcloud-text" else "opencadcloud-markup"
                    layer !in hiddenLayers
                }
            })
        }
    }
    LaunchedEffect(tool) { if (tool != "coordinates") editTable = null }
    var pendingShareSave by
        remember(draftBinding, gateway.client) {
            mutableStateOf<(((String?) -> Unit) -> Unit)?>(null)
        }
    var shareAfterSave by
        remember(draftBinding, gateway.client) { mutableStateOf<(() -> Unit)?>(null) }
    var shareSaveError by remember(filename) { mutableStateOf<String?>(null) }
    var actionIsShare by remember { mutableStateOf(true) }
    fun requestShare(action: () -> Unit, sharing: Boolean = true) {
        actionIsShare = sharing
        if (pendingShareSave == null) action()
        else {
            shareSaveError = null
            shareAfterSave = action
        }
    }
    if (shareAfterSave != null)
        AlertDialog(
            onDismissRequest = { if (!saving) shareAfterSave = null },
            title = { Text(ui("Kaydedilmemiş değişiklikler var")) },
            text = {
                Text(
                    shareSaveError?.let(::uiMessage)
                        ?: if (actionIsShare) ui("Paylaşmadan önce değişiklikler kaydedilsin mi?")
                        else ui("Kaydedilmemiş değişiklikler var")
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !saving && !busy,
                    onClick = {
                        val action = shareAfterSave
                        pendingShareSave?.invoke { problem ->
                            if (problem == null) {
                                pendingShareSave = null
                                shareAfterSave = null
                                action?.invoke()
                            } else shareSaveError = problem
                        }
                    },
                ) {
                    Text(if (actionIsShare) ui("Kaydet ve paylaş") else ui("Kaydet"))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = { shareAfterSave = null }) {
                    Text(ui("Vazgeç"))
                }
            },
        )

    LaunchedEffect(page) { if (page != "viewer" && tool == "fileActions") tool = "" }
    val popup = tool == "markup"
    var draftKind by rememberSaveable { mutableStateOf("Issue") }
    val draftSaver =
        androidx.compose.runtime.saveable.listSaver<
            androidx.compose.runtime.snapshots.SnapshotStateMap<String, String>,
            String,
        >(
            save = { draft -> draft.entries.flatMap { listOf(it.key, it.value) } },
            restore = { values -> values.chunked(2).map { it[0] to it[1] }.toMutableStateMap() },
        )
    // Keep the open form and pending attachments with the displayed document.
    val pinKey = remember(displayedBinding?.uri, context) { displayedBinding?.uri?.let(context::pinStorageKey) }
    val issueDraft = rememberRecordDraft("${gateway.client?.accountId}:$pinKey:issue")
    val taskDraft = rememberRecordDraft("${gateway.client?.accountId}:$pinKey:task")
    val noteDraft = rememberSaveable(saver = draftSaver) { mutableStateMapOf<String, String>() }
    var editingRecordId by rememberSaveable { mutableStateOf<String?>(null) }
    // Editing a listed record must never overwrite a new pin draft in the open drawing.
    val editDraft = rememberSaveable(saver = draftSaver) { mutableStateMapOf<String, String>() }
    val recordDraft = when {
        editingRecordId != null -> editDraft
        draftKind == "Görev" -> taskDraft
        draftKind == "Not" -> noteDraft
        else -> issueDraft
    }
    val attachmentCount = recordDraft["_attachmentUris"].orEmpty().lineSequence().count { it.isNotBlank() }
    val attachmentChoices = gateway.recordChoices?.takeIf {
        draftKind != "Not" && it.project == recordDraft["_project"]
    }
    val tooManyAttachments = attachmentChoices?.acceptsAttachments(attachmentCount) == false
    val outbox = remember { RecordOutbox(context.applicationContext) }
    val allRecords by outbox.rows.collectAsState()
    val recordsReady by outbox.ready.collectAsState()
    var selectedRecordId by rememberSaveable { mutableStateOf("") }
    var recordSaving by remember { mutableStateOf(false) }
    var recordError by remember { mutableStateOf("") }
    // A Wi-Fi-only sync preference does not make a mobile data connection offline.
    val network by remember(context) { SyncNetworkPolicy.observe(context, manual = true) }
        .collectAsState(initial = false to SyncNetworkPolicy.allows(context, manual = true))
    val connected = network.second
    val trackingSpace = gateway.drawingProject?.id ?: "personal"
    var serverRecords by
        remember(gateway.client, gateway.drawingProject?.id) {
            mutableStateOf<List<LocalRecord>>(emptyList())
        }
    val syncedRecordSnapshot = allRecords.filter { it.phase == "synced" }
    var serverRecordsLoaded by
        remember(gateway.client, gateway.drawingProject?.id, page, syncedRecordSnapshot) {
            mutableStateOf(false)
        }
    val localRecords =
        allRecords.filter {
            (it.owner.isEmpty() || it.owner == gateway.client?.accountId) &&
                (it.kind == "Not" ||
                    it.project == trackingSpace ||
                    (it.project.isBlank() && it.fields["_drawing"]?.let(context::pinStorageKey) == pinKey))
        }
    val records = RecordWorkflow.merge(localRecords, serverRecords, serverRecordsLoaded)
    LaunchedEffect(page, gateway.client, gateway.drawingProject?.id, syncedRecordSnapshot, connected) {
        if (page == "issues" || page == "tasks") {
            if (!connected) {
                recordError = ""
                return@LaunchedEffect
            }
            val client = gateway.client
            if (client != null) {
                try {
                    recordError = ""
                    val kind = if (page == "tasks") "Görev" else "Issue"
                    val rows = withContext(Dispatchers.IO) { client.listRecords(kind, trackingSpace) }
                    serverRecords = serverRecords.filter { it.kind != kind } + rows
                    serverRecordsLoaded = true
                } catch (_: java.net.UnknownHostException) {
                    recordError = ui("Sunucu bulunamadı. Adresi ve bağlantını kontrol et.")
                } catch (e: Exception) {
                    recordError = e.message.orEmpty()
                }
            }
        }
    }
    var visitRecord by remember(gateway.client) { mutableStateOf<LocalRecord?>(null) }
    val selectedRecord = records.find { it.id == selectedRecordId }
        ?: visitRecord?.takeIf { it.id == selectedRecordId && it.owner == gateway.client?.accountId }
    LaunchedEffect(page, selectedRecord, recordsReady) {
        if (page == "detail" && selectedRecord == null && recordsReady) {
            route = history.lastOrNull()?.takeIf { it in listOf("issues", "tasks", "notes") } ?: "hub"
            history = history.dropLast(1)
        }
    }
    LaunchedEffect(outbox) {
        try {
            outbox.load()
        } catch (e: Exception) {
            recordError = ui("Kayıtlar okunamadı: {{p0}}", e.message)
        }
    }
    LaunchedEffect(gateway.client, recordsReady) {
        val client = gateway.client
        if (client != null && recordsReady)
            while (true) {
                outbox.sync(client)
                delay(15000)
            }
    }

    val attachments = rememberRecordAttachments(
        target = if (page == "new") RecordAttachmentTarget(
            gateway.client?.accountId, displayedBinding?.uri, displayedBinding?.revision,
            draftKind, editingRecordId, recordDraft["_remoteId"], recordDraft["_project"],
        ) else null,
        recordDraft = recordDraft,
        attachmentCount = attachmentCount,
        attachmentLimit = attachmentChoices?.attachmentCount,
        onMessage = { message = it },
    )
    var wifiOnly by remember { mutableStateOf(SyncNetworkPolicy.wifiOnly(context)) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(localMessage, message) {
        val text = localMessage.ifEmpty { message }
        if (text.isNotEmpty()) {
            if (localMessage.isNotEmpty()) onMessageConsumed()
            message = ""
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(
                    uiMessage(text),
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
            }
        }
    }
    var menuVisited by remember(canRetain, page) { mutableStateOf(route == "hub") }
    val retainMenu = canRetain && page == "viewer" && menuVisited
    fun navigate(next: String) {
        if (recordSaving) return
        if (route != next) {
            if (next == "hub") menuVisited = true
            history = history + route
            route = next
        }
        tool = ""
    }
    fun rememberLibraryTab(tab: LibraryTab) {
        libraryTab = tab
        libraryPrefs.edit().putString("last-tab", tab.name).apply()
    }
    fun openLibrary() {
        navigate(if (libraryTab == LibraryTab.CLOUD) "libraryCloud" else "files")
    }
    fun selectLibraryTab(tab: LibraryTab) {
        rememberLibraryTab(tab)
        tool = ""
        if (tab == LibraryTab.CLOUD) route = "libraryCloud"
        else {
            route = if (loaded) "files" else "viewer"
        }
    }
    @Composable
    fun DrawingLibraryPanel() {
        DrawingTabs(recentFiles, localTab, ::selectLibraryTab, linkedFolders, filesLocation,
            openFile = { if (!busy && !saving) onOpen() },
            onDocumentOpen = { uri, name ->
                if (!busy && !saving) {
                    rememberLibraryTab(LibraryTab.FILES)
                    onDocumentOpen(uri, name)
                }
            },
            onOpen = { file ->
                if (!busy && !saving) {
                    rememberLibraryTab(localTab)
                    onLocalOpen(file)
                }
            },
        )
    }
    fun showDrawing() {
        route = "viewer"
        history = emptyList()
        tool = ""
    }
    var destination by remember { mutableStateOf<PinTarget?>(null) }
    var marker by remember(viewerRequest) { mutableStateOf<MeasurePoint?>(null) }
    var pinPreview by remember(viewerRequest, gateway.client, tool, route) { mutableStateOf<LocalRecord?>(null) }
    fun visitPin(target: PinTarget) {
        if (busy || saving) { target.clearTemp(); return }
        val record = selectedRecord
        fun focus() {
            visitRecord = record
            destination = target
            showDrawing()
        }
        if (pinBinding?.uri == target.uri) focus()
        else onPinOpen(android.net.Uri.parse(target.uri), target.name, ::focus) { target.clearTemp() }
    }
    LaunchedEffect(destination, busy, loaded, pinBinding, viewer, viewerRequest) {
        val target = destination ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        val view = viewer ?: return@LaunchedEffect
        val binding = pinBinding
        if (!loaded || binding == null ||
            (binding.uri != target.uri && binding.revision != target.hash)) {
            message = ui("İlgili çizim açılamadı.")
        } else {
            val t = view.transform
            val pose = pinPose(target,binding.frame,t)
            if (pose != null) {
                view.markupCamera(pose.center,t.width/2f,t.height/2f,pose.zoom*minOf(t.width,t.height)/2)
                view.releaseMarkupCamera()
                marker = pose.point
            }
        }
        destination = null
        target.clearTemp()
    }
    fun returnToRecord() {
        marker = null
        val record = visitRecord ?: return
        selectedRecordId = record.id
        history = listOf("viewer", if (record.kind == "Görev") "tasks" else "issues")
        route = "detail"
        tool = ""
    }
    val pinIdentity = Triple(pinOwner to uploadGeneration, pinBinding to pinLink.takeIf { draftBinding == null }, draftKind)
    val canPin = loaded && !busy && !saving && pinBinding != null &&
        (draftBinding != null || RecordWorkflow.confirmedPin(pinLink, gateway.client?.accountId.orEmpty(), pinBinding))
    val placingPin = tool == "pin" && page == "viewer"
    var placement by remember(pinIdentity, placingPin, viewerRequest) { mutableStateOf<PinPlacement?>(null) }
    val currentPinIdentity by rememberUpdatedState(pinIdentity)
    var askToUpload by remember(pinIdentity) { mutableStateOf(false) }
    var pickPinFolder by remember(pinIdentity) { mutableStateOf<UploadChoice?>(null) }
    var pinUploadBusy by remember(pinIdentity) { mutableStateOf(false) }

    val pinInput = canPin && !pinUploadBusy && !askToUpload && pickPinFolder == null
    fun openPinnedRecord(afterUpload: Boolean = false) {
        val selected = placement ?: return
        val binding = pinBinding ?: return
        val owner = gateway.client?.accountId.orEmpty()
        if (pinUploadBusy || owner.isBlank()) return
        pinUploadBusy = true
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) {
                    resolvePin(DrawingSync(context.applicationContext), pending = true)
                }
                if (currentPinIdentity != pinIdentity || tool != "pin" || placement !== selected ||
                    generationAtRender != CloudSessionStore.changes.value) return@launch
                if (fresh == null || fresh.first != binding || (draftBinding == null && fresh.second != pinLink)) {
                    uploadError = ui("Bulut bağlantısı okunamadı.")
                    return@launch
                }
                if (selected.bindDraft(recordDraft, binding, filename, fresh.second, owner, gateway.user)) {
                    navigate("new")
                } else if (afterUpload || draftBinding == null) {
                    uploadError = ui("Bulut bağlantısı okunamadı.")
                } else askToUpload = true
            } finally {
                pinUploadBusy = false
            }
        }
    }

    fun queuePinDrawing(choice: UploadChoice, destination: CloudDestination) {
        if (currentPinIdentity != pinIdentity || tool != "pin" || choice.expected.binding != draftBinding) return
        pickPinFolder = null
        askToUpload = false
        pinUploadBusy = true
        onQueueCloud(choice, destination) { result ->
            pinUploadBusy = false
            if (currentPinIdentity == pinIdentity && tool == "pin") {
                result.fold(
                    { openPinnedRecord(afterUpload = true) },
                    { uploadError = it.message ?: ui("Bulut bağlantısı okunamadı.") },
                )
            }
        }
    }

    val pinChoice = pickPinFolder
    if (pinChoice != null) {
        CloudDestinationPicker(
            gateway.client, filename,
            onDismiss = { pickPinFolder = null },
            onSelect = { if (pickPinFolder === pinChoice) queuePinDrawing(pinChoice, it) },
            cachedProjects = gateway.projects,
        )
    } else if (askToUpload) {
        AlertDialog(
            onDismissRequest = { askToUpload = false },
            title = { Text(ui("Buluta kaydet")) },
            text = {
                Text(ui("Kaydı oluşturmadan önce dosyayı buluta kaydedin. Çevrimdışıysanız bağlantı geldiğinde yüklenecek."))
            },
            confirmButton = {
                TextButton(enabled = !pinUploadBusy, onClick = {
                    pinUploadBusy = true
                    onCloudDestination(generationAtRender) { result ->
                        pinUploadBusy = false
                        if (currentPinIdentity == pinIdentity && askToUpload) {
                            askToUpload = false
                            result.fold(
                                { choice ->
                                    if (choice.expected.binding != draftBinding) uploadError = ui("Çizimi yeniden açın.")
                                    else if (choice.linked == null) pickPinFolder = choice
                                    else queuePinDrawing(choice, choice.linked)
                                },
                                { uploadError = it.message ?: ui("Bulut bağlantısı okunamadı.") },
                            )
                        }
                    }
                }) { Text(ui("Buluta kaydet")) }
            },
            dismissButton = {
                TextButton(onClick = { askToUpload = false }) { Text(ui("Vazgeç")) }
            },
        )
    }
    var pendingTracking by rememberSaveable(viewerRequest) { mutableStateOf<String?>(null) }
    fun openTracking(action: String) {
        // Recheck after login, before touching a draft shared by unbound views.
        if ((action == "Issue" || action == "Görev") && !canPin) {
            pendingTracking = null
            if (route == "trackingLogin") showDrawing()
            return
        }
        val client = gateway.client
        if (client == null || gateway.user.isBlank()) {
            pendingTracking = action
            navigate("trackingLogin")
            return
        }
        pendingTracking = null
        when (action) {
            "issues", "tasks" -> navigate(action)
            "Issue", "Görev" -> {
                showDrawing()
                draftKind = action
                editingRecordId = null
                tool = "pin"
            }
        }
    }
    // Resume only after composition has switched to the signed-in account's drafts.
    LaunchedEffect(route, gateway.client, gateway.user, pendingTracking) {
        if (route == "trackingLogin" && gateway.client != null && gateway.user.isNotBlank())
            pendingTracking?.let { openTracking(it) } ?: showDrawing()
    }
    fun back() {
        if (recordSaving) return
        if (pinPreview != null) { pinPreview = null; return }
        if (page == "viewer" && marker != null && tool.isEmpty()) {
            returnToRecord()
        } else if (page == "detail" && history.lastOrNull() in listOf("tasks", "issues", "notes")) {
            route = history.last()
            history = history.dropLast(1)
        } else showDrawing()
    }
    var datePicker by remember { mutableStateOf<android.app.DatePickerDialog?>(null) }
    DisposableEffect(Unit) { onDispose { datePicker?.dismiss() } }
    // An open is an event even for the same URI or filename. Don't reset
    // navigation for quiet saves, theme changes or ordinary recomposition.
    LaunchedEffect(viewerRequest) {
        if (viewerRequest != 0) {
            showDrawing()
            attachments.dismissMenu()
            backgroundDialog = false
            projectPicker = false
            uploadPicker = null
            uploadError = null
            shareAfterSave = null
            datePicker?.dismiss()
            datePicker = null
        }
    }
    NavigationBackHandler({ pinPreview != null || marker != null || route != "viewer" || history.isNotEmpty() || tool.isNotEmpty() || popup }) { back() }
    CompositionLocalProvider(LocalContentColor provides Ink) {
        Box(Modifier.fillMaxSize().background(Base)) {
            ViewerSurface(controls, onCreated = { viewer = it }, collapseTabs = { tabsExpanded = false })
            if (!loaded && !switchingTab) Box(Modifier.fillMaxSize().background(Base))
            if (page == "viewer") {
                RetainedPanel({ route == "viewer" }, retain = canRetain) {
                    DrawingDotBackground(viewer, Accent.copy(alpha = .24f), loaded || switchingTab)
                    if (!loaded && !busy)
                        DrawingLibraryPanel()
                }
            }
            // The same DWG stays on screen during a quiet rebuild. Keep the pin data and
            // thumbnails mounted, but disable hit testing until the new frame is ready.
            if (loaded && (!busy || quietReload) && pinBinding != null && page == "viewer") {
                viewer?.let { view ->
                    val canTapPins = !busy && !saving && pinPreview == null
                    val layerMenu = tool == "fileActions" || tool == "layers"
                    gateway.client?.let { client ->
                        DrawingMarkers(view, pinBinding, pinLink, client, allRecords,
                            visitRecord?.takeIf { marker != null }, tool.isEmpty() && canTapPins,
                            showIssues = visibility.issues, showTasks = visibility.tasks
                        ) { pin ->
                            tabsExpanded = false
                            val t = view.transform
                            val target = PinTarget(pinBinding.uri, filename, pin.world, pin.record.fields)
                            val pose = pinPose(target, pinBinding.frame, t) ?: return@DrawingMarkers
                            view.markupCamera(pose.center, t.width / 2f, t.height / 2f,
                                pose.zoom * minOf(t.width, t.height) / 2)
                            view.releaseMarkupCamera()
                            pinPreview = pin.record
                        }
                    }
                    val showMarker = if (visitRecord?.kind == "Görev") visibility.tasks else visibility.issues
                    if (tool.isEmpty() && showMarker) marker?.let { RecordMarker(view,it,::returnToRecord) }
                    val photoAccount = gateway.client?.let { it.base + "/" + it.accountId }.orEmpty()
                    if (draftBinding != null) key(photoAccount, draftBinding.uri) {
                        DrawingPhotos(
                            view, draftBinding, photoAccount, gateway.client, gateway.projects,
                            pinLink["_project"], placing = tool == "photos",
                            visible = (tool.isEmpty() || tool == "photos" || layerMenu) && !saving && pinPreview == null,
                            pinsInteractive = canTapPins && !layerMenu,
                            close = { tool = "drawMenu" },
                            finish = { tool = "" },
                            showPins = visibility.photos,
                        )
                    }
                }
            }
            val draftTool = when (tool) {
                "linear" -> DraftTool.LINEAR
                "aligned" -> DraftTool.ALIGNED
                else -> null
            }
            if (page == "viewer" && (tool == "edit" || draftTool != null))
                viewer?.let { view ->
                    val activeTool = tool
                    fun closeEditor() {
                        if (tool == activeTool) tool = editorParent(draftTool)
                    }
                    key(draftBinding, activeTool) {
                        DraftOverlay(
                            view,
                            draftBinding,
                            modelScale,
                            saving || busy,
                            ::closeEditor,
                            { command, layerId, done ->
                                onDraftSave(command, layerId) { problem ->
                                    done(problem)
                                    if (problem == null && draftTool != null) closeEditor()
                                }
                            },
                            onDraftList,
                            onUploadCloud,
                            onFileInfo,
                            { pendingShareSave = it },
                            initialTool = draftTool,
                            onUploadInterrupted = { problem ->
                                uploadError = ui("İşlem tamamlanamadı.") + " " + uiMessage(problem)
                            },
                            layers = layers,
                            hiddenLayerIds = hiddenDraftLayers,
                            hiddenDraftDialog = { layerId ->
                                HiddenDraftDialog(
                                    layers, visibility, setOf(layerId),
                                    dismiss = ::closeEditor,
                                    reveal = onLayers,
                                )
                            },
                        )
                    }
                }
            if (route == "viewer" && loaded && tool.isEmpty())
                viewer?.let { markupTextEdit(it, draftBinding, saving || busy, ::visibleMarkups, onMarkupChange) }
            if (page == "viewer" && tool == "pen")
                viewer?.let { view ->
                    // Saving publishes the hash before the new frame and pen handles are ready.
                    // Keep the old overlay until the refreshed drawing is presented.
                    val presented = remember(view, viewerRequest) { mutableStateOf(draftBinding) }
                    val source = if (saving || busy) presented.value else draftBinding
                    SideEffect { presented.value = source }
                    if (source != null) PenOverlay(view, source, saving || busy,
                        { tool = "drawMenu" }, onPenList, onPenSave, pen, hiddenDraftLayers) { ids ->
                        HiddenDraftDialog(layers, visibility, ids, { tool = "drawMenu" }, onLayers)
                    }
                }
            if (page == "viewer" && tool in listOf("cloudMarkup", "mtext"))
                viewer?.let { view ->
                    CloudMarkupOverlay(
                        view,
                        draftBinding,
                        saving || busy,
                        {
                            tool = "drawMenu"
                            onMarkupClose()
                        },
                        onMarkupSave,
                        ::visibleMarkups,
                        onMarkupChange,
                        onUploadCloud,
                        onMarkupBatchSave,
                        { pendingShareSave = it },
                        client = gateway.client,
                        mtext = tool == "mtext",
                        initialColor = pen.color,
                        onColorSelected = pen::selectColor,
                        filename = filename,
                    )
                }
            if (placingPin && pinInput) viewer?.let { view ->
                key(pinIdentity, viewerRequest) {
                    PinPlacementOverlay(view, placement) { placement = it }
                }
            }
            if (page == "viewer" && tool.isEmpty() && loaded && !busy && !saving) viewer?.let { view ->
                DisposableEffect(view, draftBinding, hiddenLayers) {
                    view.onTableDoubleTap = if (draftBinding == null) null else { x, y ->
                        val t = view.transform
                        val at = t.model(x, y)
                        tables { list ->
                            val hit = list.firstOrNull { it.contains(at) }
                            if (hit != null && tool.isEmpty() && route == "viewer") {
                                editTable = hit
                                tool = "coordinates"
                            }
                        }
                    }
                    onDispose { view.onTableDoubleTap = null }
                }
            }
            val measuring = page == "viewer" && (tool == "measure" || tool == "area" || tool == "coordinates")
            if (measuring)
                viewer?.let { view ->
                    // Quiet save reloads change the revision before the new scene is presented.
                    // Keep the current table and its draft together until the editor exits.
                    val editorBinding = if (tool == "coordinates") remember(view, viewerRequest) { draftBinding } else draftBinding
                    MeasurementOverlay(
                        view,
                        editorBinding,
                        editorBinding?.frame ?: controls.modelFrame,
                        modelScale,
                        unitCode,
                        tool,
                        filename,
                        saving || busy,
                        onCoordinateSave,
                        editTable?.takeIf { it.source == editorBinding },
                        ::tables,
                        { editTable = it },
                        { tool = it },
                        { tool = "" },
                        ramCoordinates = ramCoordinates,
                    )
                }
            if (page != "viewer") Box(Modifier.fillMaxSize().background(Base))
            if (page == "files") DrawingLibraryPanel()
            val panelPage = if (retainMenu) "hub" else page
            if (panelPage != "viewer" && panelPage != "files") RetainedPanel(
                visible = { route != "viewer" },
                retain = retainMenu,
            ) {
                Column(
                    Modifier.align(Alignment.TopCenter)
                        .widthIn(max = layout.contentWidth)
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .background(Base)
                        .then(
                            if (page == "cloud" || page == "sync-flow") Modifier
                            else {
                                val scroll = key(panelPage) { rememberScrollState() }
                                if (retainMenu) LaunchedEffect(scroll) {
                                    snapshotFlow { route }.collect {
                                        if (it == "viewer" && scroll.value != 0) scroll.scrollTo(0)
                                    }
                                }
                                Modifier.verticalScroll(scroll)
                            }
                        )
                        .padding(
                            start = if (cloudTab) 18.dp else layout.edge * 1.8f,
                            end = if (cloudTab) 18.dp else layout.edge * 1.8f,
                            top = if (cloudTab) 18.dp else layout.gap * 2,
                            bottom = layout.contentBottom,
                        )
                ) {
                    if (cloudTab) LibraryHeader(LibraryTab.CLOUD, ::selectLibraryTab)
                    val showOffline = !connected && panelPage in listOf(
                        "hub", "cloud", "connect", "sync-flow", "issues", "tasks", "notes", "detail", "new"
                    )
                    val cloudActions = panelPage == "cloud" && gateway.user.isNotEmpty()
                    val priority = panelPage == "new" && draftKind != "Not"
                    val report = panelPage == "hub" && loaded && accuracy.hasWarnings
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            when (panelPage) {
                                "hub" -> "OpenCadCloud"
                                "cloud" -> ui("Bulut")
                                "settings" -> ui("Tercihler")
                                "sync-flow" -> ui("Eşitleme akışı")
                                "issues" -> ui("Issue’lar")
                                "tasks" -> ui("Görevler")
                                "notes" -> ui("Notlar")
                                "detail" ->
                                    "${selectedRecord?.kind.orEmpty()} ${selectedRecord?.number?.takeIf{it.isNotBlank()}?.let{"#$it"}.orEmpty()}"
                                "new" ->
                                    if (editingRecordId != null) ui("{{p0}} düzenle", ui(draftKind))
                                    else ui("{{p0}} oluştur", ui(draftKind))
                                else -> ui("Bulut")
                            },
                            color =
                                if (page == "new" && draftKind == "Görev") {
                                    if (light) Color(0xffa46012) else Color(0xffffc477)
                                } else if (page == "new") Accent else Ink,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = (-.7).sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (showOffline) OfflineBadge()
                        else if (report) TextButton(onClick = onReport) { Text(ui("Çizim doğruluğu")) }
                        else if (priority) PriorityField(recordDraft)
                        else if (cloudActions) CloudHeaderActions(gateway, onProjects = { projectPicker = true })
                    }
                    if (showOffline && (cloudActions || priority || report)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (report) TextButton(onClick = onReport) { Text(ui("Çizim doğruluğu")) }
                            else if (priority) PriorityField(recordDraft)
                            else CloudHeaderActions(gateway, onProjects = { projectPicker = true })
                        }
                    }
                    if (page == "connect" && gateway.user.isEmpty())
                        Text(
                            ui("Dosyalarınızı bulutta yönetmek için giriş yapın."),
                            color = Muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    Spacer(Modifier.height(18.dp))
                    when (panelPage) {
                        "hub" -> {
                            Glass(Modifier.fillMaxWidth(), RoundedCornerShape(17.dp)) {
                                Row(
                                    Modifier.padding(13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Glyph("building", Accent)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            gateway.user.ifBlank { ui("Çalışma alanın") },
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            ui("Proje ve ekibinle devam et"),
                                            fontSize = 12.sp,
                                            color = Muted,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            if (gateway.user.isEmpty()) navigate("connect")
                                            else
                                                gateway.logout { message = ui("Oturum kapatıldı.") }
                                        },
                                        enabled = !gateway.busy,
                                    ) {
                                        if (gateway.user.isNotEmpty()) {
                                            Glyph("logout")
                                            Spacer(Modifier.width(8.dp))
                                        }
                                        Text(
                                            if (gateway.user.isEmpty()) ui("Bağlan")
                                            else ui("Çıkış yap")
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            Entry(ui("Notlar"), ui("Kişisel ve paylaşılan"), "file") {
                                navigate("notes")
                            }
                            Text(
                                ui("KİŞİSEL"),
                                fontSize = 11.sp,
                                color = Muted,
                                modifier = Modifier.padding(top = 20.dp, bottom = 6.dp),
                            )
                            Entry(
                                ui("Eşitleme akışı"),
                                ui("Bekleyen yüklemeler ve dosya durumları"),
                                "cloud",
                            ) {
                                navigate("sync-flow")
                            }
                            Entry(ui("Tercihler"), ui("Görünüm ve dosya eşitleme"), "settings") {
                                navigate("settings")
                            }
                        }
                        "cloud" -> {
                            GatewayFiles(
                                gateway,
                                { navigate("connect") },
                                { file, name ->
                                    rememberLibraryTab(LibraryTab.CLOUD)
                                    onCloudOpen(file, name)
                                },
                            )
                        }
                        "sync-flow" -> {
                            SyncFlowPage(gateway.client)
                        }
                        "settings" -> DrawingSettings(
                            recentCount = recentFiles.size,
                            idle = !busy && !saving && !loaded,
                            wifiOnly = wifiOnly,
                            onWifiOnly = { wifiOnly = it },
                            onBackground = { backgroundDialog = true },
                            onClearRecent = onClearRecent,
                        )
                        "connect" -> {
                            GatewayLogin(gateway, showBrand = !cloudTab) {
                                if (route != "trackingLogin" && route == basePage) {
                                    history = listOf("viewer")
                                    if (!cloudTab) route = "cloud"
                                    tool = ""
                                }
                            }
                        }
                        "issues",
                        "tasks",
                        "notes" -> {
                            val type =
                                if (page == "tasks") "Görev"
                                else if (page == "issues") "Issue" else "Not"
                            records
                                .filter { it.kind == type }
                                .forEach { record ->
                                    Entry(
                                        (if (record.number.isNotBlank()) "#${record.number} · "
                                        else "") + record.fields["Başlık"].orEmpty(),
                                        uiMessage(record.status),
                                        if (type == "Görev") "tasks" else "pin",
                                    ) {
                                        selectedRecordId = record.id
                                        navigate("detail")
                                    }
                                }
                            if (records.none { it.kind == type })
                                Text(ui("Henüz kayıt yok."), color = Muted)
                            if (recordError.isNotBlank())
                                Text(
                                    uiMessage(recordError),
                                    color = MaterialTheme.colorScheme.error,
                                )
                        }
                        "detail" -> {
                            selectedRecord?.let { record ->
                                Text(uiMessage(record.status), color = Muted, fontSize = 12.sp)
                                if (record.number.isBlank() && record.kind != "Not")
                                    Text(ui("Numara bekleniyor"), color = Accent)
                                val details = remember(record, pinBinding, filename, recentFiles) {
                                    val fields = record.fields
                                    val name = when {
                                        !fields["_drawingName"].isNullOrBlank() -> null
                                        pinKey != null && fields["_drawing"]?.let(context::pinStorageKey) == pinKey -> filename
                                        !fields["_drawing"].isNullOrBlank() -> null
                                        else -> recentFiles.firstOrNull {
                                            it.file.parentFile?.name == fields["_sourceHash"]
                                        }?.name
                                    }
                                    if (name == null) record
                                    else record.copy(fields = fields + ("_drawingName" to name))
                                }
                                RecordDetails(details, gateway.client, outbox, pinBinding, ::visitPin, connected)
                                if (
                                    record.remote.isEmpty() &&
                                        record.phase !in listOf("sending", "uncertain")
                                )
                                    TextButton(
                                        onClick = {
                                            draftKind = record.kind
                                            editDraft.clear()
                                            editDraft.putAll(record.fields)
                                            editingRecordId = record.id
                                            navigate("new")
                                        }
                                    ) {
                                        Glyph("settings")
                                        Spacer(Modifier.width(8.dp))
                                        Text(if (record.kind == "Not") ui("Düzenle") else ui("Düzenle / projeye bağla"))
                                    }
                            }
                        }

                        "new" -> {
                            val recordAccent =
                                if (draftKind == "Görev") {
                                    if (light) Color(0xffa46012) else Color(0xffffc477)
                                } else Accent
                            MaterialTheme(
                                colorScheme =
                                    MaterialTheme.colorScheme.copy(
                                        primary = recordAccent,
                                        primaryContainer = recordAccent.copy(alpha = .24f),
                                        secondaryContainer = recordAccent.copy(alpha = .24f),
                                    )
                            ) {
                                if (draftKind == "Not")
                                    NoteFields(gateway, recordDraft) { navigate("connect") }
                                else {
                                    Text(
                                        if (recordDraft["_project"] == "personal") ui("Kişisel Alan") else ui("Açık · Cihaza kaydedilecek"),
                                        fontSize = 12.sp,
                                        color = Muted,
                                    )
                                    Spacer(Modifier.height(12.dp))
                                    listOf(
                                            "Başlık",
                                            "Açıklama",
                                            "Konum ayrıntıları",
                                            "Başlangıç tarihi",
                                            "Son tarih",
                                        )
                                        .forEach { label ->
                                            if (label == "Konum ayrıntıları")
                                                RecordProjectFields(gateway, recordDraft) {
                                                    navigate("connect")
                                                }
                                            if (
                                                label == "Başlangıç tarihi" || label == "Son tarih"
                                            ) {
                                                OutlinedButton(
                                                    modifier =
                                                        Modifier.fillMaxWidth()
                                                            .padding(top = 10.dp),
                                                    onClick = {
                                                        val now = java.util.Calendar.getInstance()
                                                        datePicker = android.app
                                                            .DatePickerDialog(
                                                                context,
                                                                { _, y, m, d ->
                                                                    recordDraft[label] =
                                                                        "%04d-%02d-%02d"
                                                                            .format(y, m + 1, d)
                                                                },
                                                                now.get(java.util.Calendar.YEAR),
                                                                now.get(java.util.Calendar.MONTH),
                                                                now.get(
                                                                    java.util.Calendar.DAY_OF_MONTH
                                                                ),
                                                            )
                                                            .also { dialog ->
                                                                dialog.setOnDismissListener { datePicker = null }
                                                                dialog.show()
                                                            }
                                                    },
                                                ) {
                                                    Text(
                                                        ui(label) +
                                                            ": " +
                                                            (recordDraft[label] ?: ui("Seç"))
                                                    )
                                                }
                                            } else
                                                OutlinedTextField(
                                                    value = recordDraft[label] ?: "",
                                                    onValueChange = { recordDraft[label] = it },
                                                    label = { Text(ui(label)) },
                                                    minLines = if (label == "Açıklama") 3 else 1,
                                                    modifier =
                                                        Modifier.fillMaxWidth().padding(top = 10.dp),
                                                )
                                        }
                                    Spacer(Modifier.height(16.dp))
                                    Glass(Modifier.fillMaxWidth(), RoundedCornerShape(17.dp)) {
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable(onClick = attachments.openMenu)
                                                .padding(16.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Glyph("photo", recordAccent)
                                            Spacer(Modifier.width(12.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    ui("Foto / dosya ekle") + " · $attachmentCount" +
                                                        (attachmentChoices?.attachmentCount?.let { " / $it" } ?: ""),
                                                    fontWeight = FontWeight.Medium,
                                                )
                                                Text(
                                                    ui("Kamera, görsel veya belge seç"),
                                                    fontSize = 11.sp,
                                                    color = Muted,
                                                )
                                            }
                                            Glyph("attach", recordAccent)
                                        }
                                    }
                                    if (tooManyAttachments)
                                        Text(ui("Ekler") + " · " + ui("En fazla") + " " + attachmentChoices?.attachmentCount,
                                            color = MaterialTheme.colorScheme.error)
                                    key(draftKind) {
                                        AttachmentPreview(
                                            recordDraft["Ekler"].orEmpty(),
                                            recordDraft["_attachmentUris"].orEmpty(),
                                            onEdit = attachments.edit,
                                            onRemove = attachments.remove,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (page == "viewer" && (popup || tool == "fileActions"))
                Box(Modifier.fillMaxSize().pointerInput(tool) { detectTapGestures { tool = "" } })
            if (backgroundDialog)
                DrawingBackgroundDialog(
                    drawingBackground,
                    light,
                    onTheme,
                    {
                        drawingBackground = it
                        drawingPrefs.edit().putString("background", it).apply()
                        backgroundDialog = false
                    },
                    { backgroundDialog = false },
                )
            val trackingActions = popup && page == "viewer" && loaded && !busy && !saving
            val fileActions = page == "viewer" && tool == "fileActions"
            val noticeBottom = if (trackingActions || fileActions) layout.popupBottom + layout.actionHeight
                else layout.dockHeight + layout.dockBottom
            if (page == "viewer" && !loaded && !busy && status != "DWG seçerek başlayın")
                Text(
                    uiMessage(status),
                    color = Accent,
                    fontSize = 12.sp,
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(start = 20.dp, end = 20.dp, bottom = noticeBottom + 8.dp),
                )
            if (trackingActions)
                CompactActions(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = layout.popupBottom),
                    count = 4,
                ) {
                    FilesBarButton("issues", ui("Issue listesi"), Modifier.weight(1f)) {
                        openTracking("issues")
                    }
                    FilesBarButton("tasks", ui("Görevler"), Modifier.weight(1f)) {
                        openTracking("tasks")
                    }
                    listOf("Issue" to "pin", "Görev" to "tasks").forEach { (kind, icon) ->
                        FilesBarButton(icon, ui("{{p0}} oluştur", ui(kind)), Modifier.weight(1f),
                            canPin) {
                            openTracking(kind)
                        }
                    }
                }
            if (page == "viewer" && tool == "drawMenu" && loaded) {
                DrawingToolPanel(
                    Modifier.align(Alignment.BottomCenter),
                    enabled = canDraw,
                ) { tool = it }
            }
            if (fileActions)
                DrawingFileActions(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = layout.popupBottom),
                    loaded = loaded,
                    hasSource = draftBinding != null,
                    hasSavedCopy = savedRamBinding != null,
                    hasLocalCopy = ramLocalCopy && ramPinBinding != null,
                    canCopy = ramPinBinding != null && (ramLocalCopy || android.net.Uri.parse(ramPinBinding.uri).scheme == "content"),
                    enabled = !busy && !saving,
                    onOpen = {
                        if (loaded) openLibrary() else {
                            navigate("viewer")
                            onOpen()
                        }
                    },
                    onLayers = {
                        tool = "layers"
                    },
                    onSave = { requestShare(onSaveLocal, false) },
                    onUpload = { requestShare(onUploadCloud, false) },
                    onShare = { requestShare(onShareLocal) },
                    onShareLink = { requestShare(onShareLink) },
                    onPinShortcut = onPinShortcut,
                )
            if (
                !LocalMarkupCanvas.current.value && !measuring && !(page == "viewer" &&
                    (tool == "cloudMarkup" || tool == "mtext" || tool == "pen" || tool == "drawMenu" ||
                        tool == "edit" || tool == "photos" || draftTool != null))
            ) DockPanels(page, retainMenu, { route == "hub" }) { dockPage ->
                Glass(
                    Modifier.align(Alignment.BottomCenter)
                        .widthIn(max = layout.dockWidth)
                        .padding(horizontal = layout.edge, vertical = layout.dockBottom)
                        .fillMaxWidth()
                ) {
                    AdaptiveDockRow(
                        when {
                            tool == "pin" -> 3
                            dockPage == "viewer" -> if (loaded || switchingTab) 6 else if (showFolderAction) 4 else 3
                            dockPage in listOf("new", "issues", "tasks", "notes") -> 3
                            dockPage == "files" -> if (insideFolder) 2 else if (showFolderAction) 4 else 3
                            dockPage == "cloud" -> 3
                            else -> 2
                        }
                    ) {
                        when {
                            tool == "pin" && dockPage == "viewer" -> {
                                DockButton("close", ui("Araçtan çık")) {
                                    tool = ""
                                }
                                DockButton("undo", ui("Son noktayı kaldır"), enabled = pinInput && placement != null) {
                                    placement = null
                                }
                                DockButton("check", ui("Onayla"), enabled = pinInput && placement != null) {
                                    if (placingPin && pinInput) openPinnedRecord()
                                }
                            }
                            dockPage == "new" -> {
                                DockButton("back", ui("Geri")) { back() }
                                TextButton(
                                    modifier =
                                        Modifier.width(
                                            LocalDockSlotWidth.current ?: layout.minimumActionWidth
                                        ),
                                    contentPadding = PaddingValues(0.dp),
                                    onClick = {
                                        val fields = recordDraft.toMap()
                                        val editId = editingRecordId
                                        val kind = draftKind
                                        val owner = gateway.client?.accountId.orEmpty()
                                        val client = gateway.client
                                        recordSaving = true
                                        recordError = ""
                                        scope.launch {
                                            try {
                                                outbox.save(kind, fields, owner, editId)
                                                if (kind != "Not") {
                                                    // A failed wake-up must not turn a durable save into a second draft.
                                                    runCatching { DrawingSync.schedule(context.applicationContext) }
                                                }
                                                recordDraft.clear()
                                                editingRecordId = null
                                                tool = ""
                                                recordSaving = false
                                                navigate(
                                                    if (kind == "Görev") "tasks"
                                                    else if (kind == "Not") "notes" else "issues"
                                                )
                                                if (client != null)
                                                    scope.launch { outbox.sync(client) }
                                            } catch (e: Exception) {
                                                recordError = e.message ?: ui("Kaydedilemedi.")
                                                message = recordError
                                            } finally {
                                                recordSaving = false
                                            }
                                        }
                                    },
                                    enabled =
                                        recordsReady &&
                                            !tooManyAttachments &&
                                            !recordSaving &&
                                            RecordWorkflow.canSave(
                                                draftKind,
                                                recordDraft,
                                                gateway.client?.accountId.orEmpty(),
                                            ),
                                ) {
                                    DockLabel(
                                        if (draftKind == "Görev") "tasks"
                                        else if (draftKind == "Not") "file" else "pin",
                                        if (recordSaving) ui("Kaydediliyor…")
                                        else if (editingRecordId != null) ui("Kaydet")
                                        else ui("{{p0}} oluştur", ui(draftKind)),
                                    )
                                }
                                DockButton("menu", ui("Menü")) { navigate("hub") }
                            }
                            dockPage == "viewer" -> {
                                if (loaded || switchingTab)
                                    DockButton(
                                        "measure",
                                        ui("Dimension"),
                                        enabled = loaded && !busy && !saving,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        if (loaded) {
                                            tool = "measure"
                                        } else message = ui("Önce bir DWG açın.")
                                    }
                                if (loaded || switchingTab)
                                    DockButton(
                                        "edit",
                                        ui("Çizim"),
                                        selected = tool == "drawMenu",
                                        modifier = Modifier.weight(1f),
                                        enabled = canDraw,
                                    ) {
                                        tool = if (tool == "drawMenu") "" else "drawMenu"
                                    }
                                DockButton(
                                    "settings",
                                    ui("İşlemler"),
                                    selected = tool == "fileActions",
                                    modifier = Modifier.weight(1f),
                                ) {
                                    tool = if (tool == "fileActions") "" else "fileActions"
                                }
                                if (showFolderAction) FolderAction(linkedFolders, !busy && !saving)
                                if (loaded || switchingTab) DockButton("files", ui("Dosyalar"), modifier = Modifier.weight(1f), enabled = !busy && !saving) {
                                    openLibrary()
                                }
                                DockButton(
                                    "pin",
                                    ui("Takip"),
                                    selected = popup,
                                    modifier = Modifier.weight(1f),
                                    enabled = loaded && !busy && !saving,
                                ) {
                                    tool = if (popup) "" else "markup"
                                }
                                DockButton("menu", ui("Menü"), modifier = Modifier.weight(1f)) {
                                    navigate("hub")
                                }
                            }
                            dockPage in listOf("issues", "tasks", "notes") -> {
                                DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) { back() }
                                val kind =
                                    if (dockPage == "tasks") "Görev"
                                    else if (dockPage == "issues") "Issue" else "Not"
                                DockButton(
                                    if (kind == "Görev") "tasks" else "pin",
                                    ui("{{p0}} oluştur", ui(kind)),
                                    selected = true,
                                    enabled = kind == "Not" || !loaded || canPin,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    draftKind = kind
                                    editingRecordId = null
                                    if (kind == "Not") navigate("new")
                                    else if (!loaded) back()
                                    else openTracking(kind)
                                }
                                DockButton("menu", ui("Menü"), modifier = Modifier.weight(1f)) { navigate("hub") }
                            }
                            dockPage == "files" -> {
                                DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) {
                                    back()
                                }
                                if (!insideFolder) {
                                    DockButton(
                                        "files",
                                        ui("Aç"),
                                        modifier = Modifier.weight(1f),
                                        enabled = !busy && !saving,
                                    ) {
                                        navigate("viewer")
                                        onOpen()
                                    }
                                }
                                if (showFolderAction) FolderAction(linkedFolders, !busy && !saving)
                                DockButton("menu", ui("Menü"), modifier = Modifier.weight(1f)) {
                                    navigate("hub")
                                }
                            }
                            else -> {
                                DockButton("back", ui("Geri"), modifier = Modifier.weight(1f)) {
                                    back()
                                }
                                if (dockPage == "cloud")
                                    DockButton(
                                        "up",
                                        ui("Üst klasöre git"),
                                        modifier = Modifier.weight(1f),
                                        enabled = gateway.project != null && !gateway.busy,
                                    ) {
                                        gateway.back()
                                    }
                                DockButton(
                                    "menu",
                                    ui("Menü"),
                                    selected = dockPage == "hub",
                                    modifier = Modifier.weight(1f),
                                ) {
                                    navigate("hub")
                                }
                            }
                        }
                    }
                }
            }
            if (page == "viewer" && tool.isEmpty() && (!busy || switchingTab) && !saving && !LocalMarkupCanvas.current.value &&
                tabs.shown) {
                DocumentStrip(tabs, tabsExpanded, { tabsExpanded = true }, controls.onSelectTab, controls.onCloseTab)
            }
            SnackbarHost(
                snackbar,
                // Measurement and coordinate panels grow with their values and point lists.
                if (measuring) Modifier.align(Alignment.TopCenter).padding(layout.edge)
                else Modifier.align(Alignment.BottomCenter).imePadding().padding(
                    start = layout.edge, end = layout.edge, bottom = noticeBottom + 8.dp,
                ),
            )
            if (page == "viewer" && loaded && !busy) pinPreview?.let { record ->
                Surface(
                    modifier = Modifier.align(Alignment.CenterEnd).imePadding()
                        .padding(start = 32.dp, end = 12.dp, top = 12.dp,
                            bottom = layout.dockHeight + layout.dockBottom + 12.dp)
                        .widthIn(max = 370.dp).fillMaxHeight(),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 12.dp,
                ) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(ui(record.kind) + record.number.takeIf { it.isNotBlank() }?.let { " #$it" }.orEmpty(),
                                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            if (!connected) OfflineBadge()
                            IconButton(onClick = { pinPreview = null }) { Glyph("close") }
                        }
                        HorizontalDivider()
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
                            RecordDetails(record, gateway.client, outbox, pinBinding, null, connected)
                        }
                    }
                }
            }
            // The displayed frame still belongs to the previous tab until Vulkan presents.
            if (switchingTab)
                Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } })
            else if ((busy && !quietReload) || gateway.openingName.isNotEmpty())
                DrawingLoadingScreen(
                    when {
                        !busy -> gateway.openingName
                        openingKey == null -> filename
                        else -> documentLabel(openingKey, filename, rememberDrawingTimeFormat())
                    },
                    if (busy) uiMessage(status) else ui("Dosya indiriliyor…"),
                )
        }
    }
}

@Composable
private fun CloudHeaderActions(gateway: GatewayState, onProjects: () -> Unit) {
    val Accent = MaterialTheme.colorScheme.primary
    Row {
        TextButton(
            onClick = onProjects,
            enabled = !gateway.busy,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Glyph("building", Accent)
                Text(ui("Proje"), fontSize = 11.sp)
            }
        }
        TextButton(
            onClick = { gateway.offlineAction() },
            enabled = !gateway.busy,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Glyph(
                    if (gateway.offlineSelection) "check" else "download",
                    Accent,
                )
                Text(
                    if (gateway.offlineSelection) ui("Tamam")
                    else ui("Çevrimdışı yap"),
                    fontSize = 11.sp,
                )
            }
        }
        TextButton(
            onClick = { gateway.refresh() },
            enabled = !gateway.busy,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Glyph("refresh", Accent)
                Text(ui("Yenile"), fontSize = 11.sp)
            }
        }
    }
}
