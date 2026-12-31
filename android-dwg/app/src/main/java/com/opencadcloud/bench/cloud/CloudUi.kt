package com.opencadcloud.bench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

private data class OfflineChoice(
    val drawing: CloudDrawing,
    val folder: String,
    val selected: Boolean,
)

internal fun rememberCloudFolders(
    preferences: android.content.SharedPreferences?,
    client: GatewayClient,
    project: String,
    folders: List<CloudFolder>,
) {
    val key = "listing:${client.base}:${client.accountId}:$project:folders"
    val rows = org.json.JSONArray()
    for (folder in folders) rows.put(
        org.json.JSONObject().put("id", folder.id).put("parent", folder.parent).put("name", folder.name)
    )
    val value = rows.toString()
    if (preferences?.getString(key, null) != value)
        preferences?.edit()?.putString(key, value)?.apply()
}

// Rebuild the breadcrumb from the current account's listing, including renamed
// or moved folders. An incomplete or cyclic chain falls back to the project root.
internal fun browserFolderPath(folders: List<CloudFolder>, leaf: String): List<CloudFolder> {
    if (leaf.isEmpty() || leaf == "root") return emptyList()
    val byId = folders.associateBy { it.id }
    val seen = hashSetOf<String>()
    val path = mutableListOf<CloudFolder>()
    var id = leaf
    while (id.isNotEmpty() && id != "root") {
        if (!seen.add(id)) return emptyList()
        val folder = byId[id] ?: return emptyList()
        path.add(folder)
        id = folder.parent
    }
    path.reverse()
    return path
}

class GatewayState(
    private val scope: CoroutineScope,
    private val cache: File,
    private val preferences: android.content.SharedPreferences? = null,
    private val sessions: CloudSessionStore? = null,
    private val syncContext: android.content.Context? = null,
    internal val authClient: (String) -> GatewayClient = { GatewayClient(it) },
) {
    private fun rememberProjects(c: GatewayClient, list: List<CloudProject>) {
        val rows = org.json.JSONArray()
        list.forEach { rows.put(org.json.JSONObject().put("id", it.id).put("name", it.name)) }
        preferences?.edit()?.putString("spaces:${c.base}:${c.accountId}", rows.toString())?.apply()
    }

    private fun cachedProjects(c: GatewayClient): List<CloudProject> {
        val rows =
            org.json.JSONArray(
                preferences?.getString("spaces:${c.base}:${c.accountId}", "[]") ?: "[]"
            )
        return List(rows.length()) {
            rows.getJSONObject(it).let { p -> CloudProject(p.getString("id"), p.getString("name")) }
        }
    }

    private fun listingKey(c: GatewayClient, project: String, kind: String) =
        "listing:${c.base}:${c.accountId}:$project:$kind"

    internal fun loadFolders(c: GatewayClient, project: String): List<CloudFolder> {
        val key = listingKey(c, project, "folders")
        return try {
            c.folders(project).also { rememberCloudFolders(preferences, c, project, it) }
        } catch (e: java.io.IOException) {
            if (syncContext != null && !DrawingSync(syncContext).ownsSession(c.accountId))
                return emptyList()
            val rows = org.json.JSONArray(preferences?.getString(key, "[]") ?: "[]")
            List(rows.length()) {
                rows.getJSONObject(it).let { f ->
                    CloudFolder(f.getString("id"), f.getString("parent"), f.getString("name"))
                }
            }
        }
    }

    internal fun loadDrawings(
        c: GatewayClient,
        project: String,
        folder: String,
    ): List<CloudDrawing> {
        return try {
            c.drawings(project, folder)
        } catch (e: java.io.IOException) {
            syncContext?.let { DrawingSync(it).files(c.accountId, project, folder) }.orEmpty()
        }
    }

    private var locationChecked = false

    private fun projectKey(c: GatewayClient) = "last-project:${c.base}:${c.accountId}"

    private fun rememberLocation(c: GatewayClient, p: CloudProject) {
        preferences?.edit()
            ?.putString(projectKey(c), p.id)
            ?.putString(listingKey(c, p.id, "last-folder"), path.lastOrNull()?.id ?: "root")
            ?.apply()
    }

    // Defer folder and file requests until the user actually opens the cloud browser.
    internal fun restoreLocation() {
        val c = client ?: return
        if (busy || locationChecked || project != null) return
        locationChecked = true
        val prefs = preferences ?: return
        val last = prefs.getString(projectKey(c), null) ?: return
        val p = projects.firstOrNull { it.id == last } ?: return
        val folder = prefs.getString(listingKey(c, p.id, "last-folder"), null) ?: "root"
        run { selectProject(p, folder) }
    }

    private suspend fun selectProject(p: CloudProject, folder: String = "root", refresh: Boolean = false) {
        val c = client ?: error(ui("Önce giriş yapın."))
        val (available, restored, files) = withContext(Dispatchers.IO) {
            val available = loadFolders(c, p.id)
            val restored = browserFolderPath(available, folder)
            val files = loadDrawings(c, p.id, restored.lastOrNull()?.id ?: "root")
            Triple(available, restored, files)
        }
        if (client !== c) return
        locationChecked = true
        if (!refresh) {
            offlineChanges.clear()
            folderChanges.clear()
            offlineSelection = false
        }
        project = p
        folders = available
        path = restored
        drawings = files
        rememberLocation(c, p)
    }

    fun ensureProject() {
        syncContext?.let { DrawingSync.schedule(it) }
    }

    var offlineSelection by mutableStateOf(false)
    var pinnedFolders by mutableStateOf(emptySet<String>())
        private set

    private val folderChanges = mutableStateMapOf<String, Boolean>()

    fun folderChecked(f: CloudFolder) = folderChanges[f.id] ?: (f.id in pinnedFolders)

    fun toggleFolder(f: CloudFolder) {
        if (busy || !offlineSelection) return
        val selected = !folderChecked(f)
        if (selected == (f.id in pinnedFolders)) folderChanges.remove(f.id)
        else folderChanges[f.id] = selected
    }

    var folderStates by mutableStateOf(emptyMap<String, String>())
        private set

    var fileStates by mutableStateOf(emptyMap<String, String>())
        private set

    suspend fun updateStates() {
        val p = project ?: return
        val context = syncContext ?: return
        val states = withContext(Dispatchers.IO) { DrawingSync(context).fileStates(p.id) }
        val folderStatus =
            withContext(Dispatchers.IO) {
                val files = DrawingSync(context).folderStates(p.id, folders)
                val pins = FolderSync(context).state(client?.accountId.orEmpty(), p.id)
                (pins.keys + files.keys).associateWith { id ->
                    val values = listOf(pins[id], files[id])
                    when {
                        "error" in values -> "error"
                        "sync" in values -> "sync"
                        else -> "offline"
                    }
                }
            }
        val pins =
            withContext(Dispatchers.IO) {
                FolderSync(context).selected(client?.accountId.orEmpty(), p.id)
            }
        if (project == p) {
            fileStates = states
            folderStates = folderStatus
            pinnedFolders = pins
        }
    }

    private val offlineChanges = mutableStateMapOf<String, OfflineChoice>()

    fun offlineChecked(d: CloudDrawing): Boolean =
        offlineChanges[d.id]?.selected ?: (fileStates[d.id] != null)

    fun toggleOffline(d: CloudDrawing) {
        if (!offlineSelection || busy) return
        val selected = !offlineChecked(d)
        if (selected == (fileStates[d.id] != null)) offlineChanges.remove(d.id)
        else offlineChanges[d.id] = OfflineChoice(d, path.lastOrNull()?.id ?: "root", selected)
    }

    fun offlineAction() {
        if (busy) return
        if (!offlineSelection) {
            offlineChanges.clear()
            folderChanges.clear()
            offlineSelection = true
            return
        }
        val changes = offlineChanges.values.toList()
        val folderSelections = folderChanges.toMap()
        val c = client ?: return
        val p = project
        if (p == null) {
            offlineSelection = false
            return
        }
        val context = syncContext ?: return
        run {
            val failures = mutableListOf<String>()
            for ((folder, selected) in folderSelections) {
                try {
                    withContext(Dispatchers.IO) {
                        val sync = FolderSync(context)
                        // Removal retires its selection only after validating all affected links.
                        if (selected) sync.set(c.accountId, p.id, folder, true)
                        try {
                            sync.apply(c, p.id, folder, selected, cancelled = { !isActive })
                            if (selected) sync.recordResult(c.accountId, p.id, folder)
                        } catch (e: Exception) {
                            sync.recordResult(
                                c.accountId,
                                p.id,
                                folder,
                                e.message ?: ui("Klasör eşitlenemedi."),
                            )
                            throw e
                        }
                    }
                    folderChanges.remove(folder)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is GatewayFailure && e.status == 401) throw e
                    val label = folders.find { it.id == folder }?.name ?: ui("Klasör")
                    failures += "$label · ${uiMessage(e.message ?: ui("Klasör eşitlenemedi."))}"
                }
            }
            for ((drawing, folder, selected) in changes) {
                try {
                    withContext(Dispatchers.IO) {
                        val sync = DrawingSync(context)
                        if (!selected) sync.stopOffline(p.id, drawing.id, c.accountId)
                        else {
                            val target = File.createTempFile("offline-", ".dwg", cache)
                            try {
                                c.download(p.id, drawing, target) {}
                                sync.bind(c, p.id, drawing, target, folder)
                            } finally {
                                target.delete()
                                CadTextGlyphs.sidecar(target).delete()
                            }
                        }
                    }
                    offlineChanges.remove(drawing.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is GatewayFailure && e.status == 401) throw e
                    failures += "${drawing.name} · ${uiMessage(e.message ?: ui("İşlem tamamlanamadı."))}"
                }
            }
            updateStates()
            offlineSelection = failures.isNotEmpty()
            if (failures.isNotEmpty()) error = failures.joinToString("\n")
        }
    }

    var downloadBytes by mutableStateOf<java.util.concurrent.atomic.AtomicLong?>(null)
        private set

    var openingName by mutableStateOf("")
        private set

    var user by mutableStateOf("")
        private set

    var busy by mutableStateOf(false)
        private set

    var error by mutableStateOf("")
        private set

    var progress by mutableIntStateOf(-1)
        private set

    var projects by mutableStateOf(emptyList<CloudProject>())
        private set

    var project by mutableStateOf<CloudProject?>(null)
        private set

    var folders by mutableStateOf(emptyList<CloudFolder>())
        private set

    var drawings by mutableStateOf(emptyList<CloudDrawing>())
        private set

    var path by mutableStateOf(listOf<CloudFolder>())
        private set

    var drawingProject by mutableStateOf<CloudProject?>(null)
        private set

    var recordChoices by mutableStateOf<RecordChoices?>(null)
        private set

    var choicesBusy by mutableStateOf(false)
        private set

    var choicesError by mutableStateOf("")
        private set

    private var choicesJob: Job? = null
    private var choicesGeneration = 0

    private fun clearChoices() {
        choicesGeneration++
        choicesJob?.cancel()
        recordChoices = null
        choicesBusy = false
        choicesError = ""
        drawingProject = null
    }

    fun loadRecordChoices(p: CloudProject) {
        val c = client ?: return
        choicesJob?.cancel()
        val generation = ++choicesGeneration
        recordChoices = null
        choicesError = ""
        choicesBusy = true
        choicesJob =
            scope.launch {
                try {
                    val data =
                        withContext(Dispatchers.IO) {
                            val key = listingKey(c, p.id, "record-choices")
                            try {
                                c.recordChoices(p.id).also { result ->
                                    val json =
                                        org.json
                                            .JSONObject()
                                            .put("fields", org.json.JSONObject(result.fields))
                                            .put("attachmentCount", result.attachmentCount ?: 0)
                                            .put(
                                                "principals",
                                                org.json.JSONArray().apply {
                                                    result.principals.forEach {
                                                        put(
                                                            org.json
                                                                .JSONObject()
                                                                .put("type", it.type)
                                                                .put("id", it.id)
                                                                .put("label", it.label)
                                                        )
                                                    }
                                                },
                                            )
                                    preferences?.edit()?.putString(key, json.toString())?.apply()
                                }
                            } catch (e: java.io.IOException) {
                                val json =
                                    preferences?.getString(key, null)?.let {
                                        org.json.JSONObject(it)
                                    } ?: throw e
                                val fields = json.getJSONObject("fields")
                                val people = json.getJSONArray("principals")
                                RecordChoices(
                                    p.id,
                                    fields.keys().asSequence().associateWith { k ->
                                        fields.getJSONArray(k).let { a ->
                                            List(a.length()) { a.getString(it) }
                                        }
                                    },
                                    List(people.length()) {
                                        people.getJSONObject(it).let { a ->
                                            RecordPrincipal(
                                                a.getString("type"),
                                                a.getString("id"),
                                                a.getString("label"),
                                            )
                                        }
                                    },
                                    json.optInt("attachmentCount").takeIf { it > 0 },
                                )
                            }
                        }
                    if (generation == choicesGeneration) recordChoices = data
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (generation == choicesGeneration)
                        choicesError = if (e is java.net.UnknownHostException)
                            ui("Sunucu bulunamadı. Adresi ve bağlantını kontrol et.")
                        else e.message ?: ui("Seçenekler alınamadı.")
                } finally {
                    if (generation == choicesGeneration) choicesBusy = false
                }
            }
    }

    suspend fun notePeople(): List<RecordPrincipal> {
        val c = client ?: error(ui("Önce OpenCadCloud’e bağlanın."))
        val result = withContext(Dispatchers.IO) { c.notePeople() }
        check(client === c) { ui("Oturum değişti.") }
        return result
    }

    fun bindDrawingProject(value: CloudProject?) {
        if (drawingProject?.id == value?.id) return
        clearChoices()
        drawingProject = value
    }

    fun localDrawing() {
        clearChoices()
    }

    var client: GatewayClient? by mutableStateOf(null)
        private set

    private fun clearAccountView() {
        clearChoices()
        locationChecked = false
        client = null
        user = ""
        projects = emptyList()
        project = null
        path = emptyList()
        folders = emptyList()
        drawings = emptyList()
        offlineSelection = false
        offlineChanges.clear()
        folderChanges.clear()
        fileStates = emptyMap()
        folderStates = emptyMap()
        pinnedFolders = emptySet()
    }

    fun checkStoredSession() {
        if (client != null && sessions != null && sessions.sessionRevision() == null) {
            clearAccountView()
        }
    }

    private var job: Job? = null

    private var downloadSignal: CompletableJob? = null

    private fun clearOperation() {
        job = null
        busy = false
        progress = -1
        downloadSignal = null
        downloadBytes = null
        openingName = ""
    }

    fun cancelDownload() {
        val signal = downloadSignal ?: return
        job?.cancel()
        signal.cancel()
        clearOperation()
    }

    private fun run(action: suspend () -> Unit) {
        if (busy) return
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                busy = true
                error = ""
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    error =
                        when (e) {
                            is java.net.UnknownHostException ->
                                ui("Sunucu bulunamadı. Adresi ve bağlantını kontrol et.")
                            is java.net.SocketTimeoutException ->
                                ui("Sunucu yanıtı zaman aşımına uğradı. Yeniden deneyebilirsin.")
                            else -> e.message ?: ui("Bağlantı kurulamadı.")
                        }
                    if (e is GatewayFailure && e.status == 401) checkStoredSession()
                } finally {
                    // A cancelled request can finish after a retry has already started.
                    if (job === coroutineContext[Job]) clearOperation()
                }
            }
        job?.start()
    }

    fun restore() = run {
        val store = sessions ?: return@run
        val expected = store.sessionRevision() ?: return@run
        val saved = withContext(Dispatchers.IO) { store.load() } ?: return@run
        if (expected != store.sessionRevision()) return@run
        val candidate = authClient(CLOUD_ORIGIN)
        store.bind(candidate, expected)
        var offline = false
        val name =
            withContext(Dispatchers.IO) {
                try {
                    candidate.restoreSession(saved)
                } catch (e: java.io.IOException) {
                    offline = true
                    candidate.restoreSession(saved, offline = true)
                }
            }
        val list = if (offline) cachedProjects(candidate)
            else withContext(Dispatchers.IO) { candidate.projects() }
        val revision = if (offline) expected else withContext(Dispatchers.IO) {
            store.refreshIfCurrent(expected, candidate.sessionSnapshot())
        } ?: return@run
        // Logout may also win after the refresh, while waiting for the UI thread.
        val restored = store.applyRestoredSession(revision) {
            store.bind(candidate, revision)
            client = candidate
            user = name
            projects = list
        }
        if (!restored) return@run
        if (!offline) rememberProjects(candidate, list)
        syncContext?.let { DrawingSync.schedule(it) }
    }

    fun login(
        server: String,
        username: String,
        password: String,
        challenge: String?,
        code: String,
        onChallenge: (String) -> Unit,
        onSuccess: () -> Unit,
    ) = run {
        val candidate = authClient(server)
        try {
            val name = withContext(Dispatchers.IO) {
                candidate.login(username, password, challenge, code)
            }
            val list = withContext(Dispatchers.IO) { candidate.projects() }
            rememberProjects(candidate, list)
            withContext(Dispatchers.IO) { sessions?.save(candidate.sessionSnapshot(), candidate) }
            clearChoices()
            client = candidate
            user = name
            projects = list
            locationChecked = false
            project = null
            path = emptyList()
            onSuccess()
        } catch (pending: EmailCodeRequired) {
            onChallenge(pending.challenge)
            return@run
        } catch (e: Exception) {
            withContext(Dispatchers.IO) { runCatching { candidate.logout() } }
            throw e
        }
        syncContext?.let { DrawingSync.schedule(it) }
    }

    fun logout(onDone: () -> Unit) = run {
        val active = client
        sessions?.clear()
        clearAccountView()
        // Only the detached client owns the old cookies. A late response must
        // never modify a subsequent login or keep the account UI busy.
        if (active != null) scope.launch(Dispatchers.IO) {
            runCatching { active.logout() }
        }
        onDone()
    }

    fun choose(p: CloudProject) = run { selectProject(p) }

    fun enter(folder: CloudFolder) = run {
        val c = client ?: return@run
        val p = project ?: return@run
        val d = withContext(Dispatchers.IO) { loadDrawings(c, p.id, folder.id) }
        if (client !== c || project != p) return@run
        path = path + folder
        drawings = d
        rememberLocation(c, p)
    }

    fun back(): Boolean {
        if (busy) return true
        val c = client ?: return false
        val p = project ?: return false
        if (path.isEmpty()) {
            project = null
            drawings = emptyList()
            folders = emptyList()
            preferences?.edit()?.remove(projectKey(c))?.apply()
            return true
        }
        run {
            val next = path.dropLast(1)
            val d =
                withContext(Dispatchers.IO) {
                    loadDrawings(c, p.id, next.lastOrNull()?.id ?: "root")
                }
            if (client !== c || project != p) return@run
            path = next
            drawings = d
            rememberLocation(c, p)
        }
        return true
    }

    fun refresh() = run {
        val c = client ?: return@run
        val p = project
        if (p != null) {
            selectProject(p, path.lastOrNull()?.id ?: "root", refresh = true)
        } else {
            val available = withContext(Dispatchers.IO) { c.projects() }
            if (client !== c) return@run
            projects = available
            rememberProjects(c, available)
            syncContext?.let { DrawingSync.schedule(it) }
        }
    }

    fun open(d: CloudDrawing, onOpen: (android.net.Uri, String) -> Unit) = run {
        val cached =
            withContext(Dispatchers.IO) {
                project?.let { p -> syncContext?.let { DrawingSync(it).cached(p.id, d.id, client?.accountId) } }
            }
        if (cached != null) {
            drawingProject = project
            onOpen(cached, d.name)
            syncContext?.let { DrawingSync.schedule(it) }
            return@run
        }
        openingName = d.name
        val bytes = java.util.concurrent.atomic.AtomicLong()
        downloadBytes = bytes
        val c = client ?: error(ui("Önce giriş yapın."))
        val p = project ?: error(ui("Proje seçin."))
        val signal = Job()
        downloadSignal = signal
        val folder = path.lastOrNull()?.id ?: "root"
        val uri = withContext(Dispatchers.IO) {
            val dir = File(cache, "cloud-input").apply { mkdirs() }
            val target = File.createTempFile("drawing-", ".dwg", dir)
            try {
                c.download(p.id, d, target, onBytes = bytes::set, transfer = signal) { value ->
                    scope.launch { if (downloadBytes === bytes) progress = value }
                }
                // Serialize Back and the handoff to persistent storage on the UI thread.
                withContext(Dispatchers.Main.immediate) {
                    ensureActive()
                    downloadSignal = null
                    downloadBytes = null
                    drawingProject = p
                }
                val context = syncContext ?: error(ui("Kalıcı dosya deposu hazır değil. Yeniden deneyin."))
                DrawingSync(context).bind(c, p.id, d, target, folder)
            } finally {
                signal.complete()
                target.delete()
                CadTextGlyphs.sidecar(target).delete()
            }
        }
        onOpen(uri, d.name)
    }
}

@Composable
fun GatewayLogin(state: GatewayState, showBrand: Boolean = true, onSuccess: () -> Unit) {
    val server = CLOUD_ORIGIN
    val loginScope = rememberCoroutineScope()
    var accountDialog by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var resetBusy by remember { mutableStateOf(false) }
    var resetMessage by remember { mutableStateOf("") }
    if (accountDialog.isNotEmpty())
        AlertDialog(
            onDismissRequest = { if (!resetBusy) accountDialog = "" },
            title = {
                Text(if (accountDialog == "forgot") ui("Şifremi unuttum") else ui("Kayıt ol"))
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (accountDialog == "forgot") {
                        Text(ui("Şifre sıfırlama bağlantısı için e-posta adresinizi girin."))
                        OutlinedTextField(
                            email,
                            { email = it },
                            label = { Text(ui("E-posta")) },
                            singleLine = true,
                            enabled = !resetBusy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        )
                        if (resetMessage.isNotEmpty())
                            Text(uiMessage(resetMessage), modifier = Modifier.padding(top = 12.dp))
                    } else {
                        Text(
                            ui(
                                "Hesap açmak için şirket yöneticinizden davet isteyin. Davet bağlantısından kaydınızı tamamlayıp burada giriş yapabilirsiniz."
                            )
                        )
                        RegistrationLinks()
                    }
                }
            },
            confirmButton = {
                if (accountDialog == "forgot")
                    TextButton(
                        enabled = !resetBusy && email.isNotBlank(),
                        onClick = {
                            resetBusy = true
                            resetMessage = ""
                            loginScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        state.authClient(server).requestPasswordReset(email)
                                    }
                                    resetMessage =
                                        ui(
                                            "Adresiniz kayıtlıysa şifre sıfırlama bağlantısı gönderildi."
                                        )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    resetMessage =
                                        e.message ?: ui("İstek gönderilemedi. Yeniden deneyin.")
                                } finally {
                                    resetBusy = false
                                }
                            }
                        },
                    ) {
                        Text(if (resetBusy) ui("Gönderiliyor…") else ui("Bağlantı gönder"))
                    }
                else TextButton(onClick = { accountDialog = "" }) { Text(ui("Tamam")) }
            },
            dismissButton = {
                if (accountDialog == "forgot")
                    TextButton(enabled = !resetBusy, onClick = { accountDialog = "" }) {
                        Text(ui("Kapat"))
                    }
            },
        )
    var username by remember { mutableStateOf("") }
    // Credentials intentionally are not saveable and never enter logs or disk.
    var revealPassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var challenge by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }

    fun clearLogin() {
        revealPassword = false
        password = ""
        challenge = null
        code = ""
    }

    LaunchedEffect(challenge) {
        if (challenge != null) {
            delay(300_000L)
            clearLogin()
        }
    }
    if (state.user.isNotEmpty()) {
        Text(ui("{{p0}} olarak bağlısın.", state.user))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            OutlinedButton(
                onClick = { state.logout { password = "" } },
                enabled = !state.busy,
                modifier = Modifier.padding(top = 12.dp),
            ) {
                Glyph("logout")
                Spacer(Modifier.width(10.dp))
                Text(ui("Çıkış yap"))
            }
        }
    } else {
        if (showBrand) Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                color = MaterialTheme.colorScheme.background,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
            ) {
                AppLogo(Modifier.size(88.dp))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "OpenCadCloud",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
        if (challenge != null) {
            OutlinedTextField(
                code,
                { input ->
                    if (input.length <= 6 && input.all { it in '0'..'9' }) code = input
                },
                label = { Text(ui("E-posta doğrulama kodu")) },
                supportingText = { Text(username) },
                singleLine = true,
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            OutlinedTextField(
                username,
                { username = it },
                label = { Text(ui("E-posta")) },
                singleLine = true,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                password,
                { password = it },
                label = { Text(ui("Parola")) },
                singleLine = true,
                enabled = !state.busy,
                visualTransformation = if (revealPassword) androidx.compose.ui.text.input.VisualTransformation.None
                    else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(enabled = !state.busy, onClick = { revealPassword = !revealPassword }) {
                        Text(if (revealPassword) ui("Gizle") else ui("Göster"))
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                revealPassword = false
                val value = password
                val digits = code
                code = ""
                if (challenge == null) password = ""
                state.login(server, username, value, challenge, digits, { pending ->
                    password = value
                    challenge = pending
                }) {
                    clearLogin()
                    onSuccess()
                }
            },
            enabled = !state.busy && username.isNotBlank() && password.isNotEmpty() &&
                (challenge == null || code.length == 6),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(ui("Giriş yap"))
        }
        if (challenge != null) {
            TextButton(enabled = !state.busy, onClick = { clearLogin() }) {
                Text(ui("Vazgeç"))
            }
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(
                enabled = !state.busy,
                onClick = {
                    resetMessage = ""
                    accountDialog = "forgot"
                },
            ) {
                Text(ui("Şifremi unuttum"))
            }
            TextButton(enabled = !state.busy, onClick = { accountDialog = "register" }) {
                Text(ui("Kayıt ol"))
            }
        }
    }
    GatewayStatus(state)
}

@Composable
fun GatewayStatus(state: GatewayState) {
    DrawingSyncStatus(state.client)
    if (state.busy) {
        Spacer(Modifier.height(12.dp))
        if (state.progress >= 0) {
            LinearProgressIndicator(
                progress = { state.progress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(ui("DWG indiriliyor · %{{p0}}", state.progress))
        } else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (state.error.isNotEmpty())
        Text(
            uiMessage(state.error),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(vertical = 16.dp),
        )
}

@Composable
fun GatewayFiles(
    state: GatewayState,
    onLogin: () -> Unit,
    onOpen: (android.net.Uri, String) -> Unit,
) {
    LaunchedEffect(state.client, state.busy) { state.restoreLocation() }
    LaunchedEffect(state.project, state.client, state.folders) {
        if (state.client == null) return@LaunchedEffect
        state.ensureProject()
        combine(DrawingSync.linkChanges, FolderSync.changes) { files, folders -> files to folders }
            .collect { state.updateStates() }
    }
    BrowserPanes(
        pane = LibraryTab.CLOUD,
        location = "cloud:${state.client?.base}:${state.client?.accountId}:${state.project?.id}:${state.path.lastOrNull()?.id}",
        navigation = {
            state.projects.forEach { project ->
                Entry(project.uiName(), "", "files") { if (!state.busy) state.choose(project) }
            }
        },
    ) {
        if (state.user.isEmpty()) {
            Text(ui("OpenCadCloud dosyalarını görmek için giriş yap."))
            Button(onClick = onLogin) { Text(ui("Giriş yap")) }
        } else {
            if (state.project == null) {
                state.projects.forEach { p ->
                    Entry(p.uiName(), "", "files", trailing = { Glyph("cloud") }) {
                        if (!state.busy) state.choose(p)
                    }
                }
            } else {
                if (state.project!!.name != "Mevcut proje")
                    Text(state.project!!.uiName() + state.path.joinToString("") { " / ${it.name}" })
                val selectedProject = state.project!!.id
                val activeClient = state.client
                if (!state.offlineSelection && activeClient != null) CloudPeople(activeClient, selectedProject)
                else Spacer(Modifier.height(16.dp))
                val parent = state.path.lastOrNull()?.id ?: "root"
                val children = state.folders.filter {
                    it.parent == parent || (parent == "root" && it.parent.isEmpty())
                }
                children.forEach { f ->
                    Entry(
                        f.name,
                        "",
                        "files",
                        trailing = {
                            val status = state.folderStates[f.id]
                            if (state.offlineSelection)
                                Checkbox(
                                    checked = state.folderChecked(f),
                                    enabled = !state.busy,
                                    onCheckedChange = { state.toggleFolder(f) },
                                )
                            else
                                Box(
                                    Modifier.semantics {
                                        contentDescription =
                                            if (status == null) ui("Çevrimiçi klasör")
                                            else ui("Çevrimdışı seçilen dosyalar içeriyor")
                                    }
                                ) {
                                    Glyph(
                                        when (status) {
                                            "offline" -> "check"
                                            "sync" -> "refresh"
                                            "error" -> "close"
                                            else -> "cloud"
                                        }
                                    )
                                }
                        },
                    ) {
                        if (!state.busy) {
                            if (state.offlineSelection) state.toggleFolder(f) else state.enter(f)
                        }
                    }
                }
                state.drawings.forEach { d ->
                    Entry(
                        d.name,
                        "${(d.size/1024)} KB",
                        "file",
                        trailing = {
                            if (state.offlineSelection)
                                Checkbox(
                                    checked = state.offlineChecked(d),
                                    enabled = !state.busy,
                                    onCheckedChange = { state.toggleOffline(d) },
                                )
                            else {
                                val status = state.fileStates[d.id]
                                if (activeClient != null)
                                    ReportContent(activeClient, selectedProject, ReportTarget("file", d.id, d.name))
                                val label =
                                    when (status) {
                                        "offline" -> ui("Çevrimdışı hazır")
                                        "sync" -> ui("Senkronize ediliyor")
                                        "error" -> ui("Senkronizasyon hatası")
                                        else -> ui("Çevrimiçi")
                                    }
                                Box(Modifier.semantics { contentDescription = label }) {
                                    Glyph(
                                        when (status) {
                                            "offline" -> "check"
                                            "sync" -> "refresh"
                                            "error" -> "close"
                                            else -> "cloud"
                                        }
                                    )
                                }
                            }
                        },
                    ) {
                        if (!state.busy) {
                            if (state.offlineSelection) state.toggleOffline(d)
                            else state.open(d, onOpen)
                        }
                    }
                }
                if (children.isEmpty() && state.drawings.isEmpty() && !state.busy)
                    Text(ui("Bu klasörde DWG bulunmuyor."))
            }
        }
        GatewayStatus(state)
    }
}

@Composable
fun ProjectPicker(state: GatewayState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui("Proje seç")) },
        text = {
            Column {
                state.projects.forEach { p ->
                    TextButton(
                        onClick = {
                            state.choose(p)
                            onDismiss()
                        },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Glyph("building")
                        Spacer(Modifier.width(10.dp))
                        Text(
                            if (p.name == "Mevcut proje") "Ana proje" else p.name,
                            Modifier.weight(1f),
                        )
                        if (state.project?.id == p.id) Glyph("check")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(ui("Kapat")) } },
    )
}
