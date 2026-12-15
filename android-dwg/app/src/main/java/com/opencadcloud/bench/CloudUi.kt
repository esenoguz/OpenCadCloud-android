package com.opencadcloud.bench

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.*

private data class OfflineChoice(
    val drawing: CloudDrawing,
    val folder: String,
    val selected: Boolean,
)

class GatewayState(
    private val scope: CoroutineScope,
    private val cache: File,
    private val preferences: android.content.SharedPreferences? = null,
    private val sessions: CloudSessionStore? = null,
    private val syncContext: android.content.Context? = null,
) {
    private fun projectKey(c: GatewayClient) = "project:${c.base}:${c.accountId}"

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

    private fun loadFolders(c: GatewayClient, project: String): List<CloudFolder> {
        val key = listingKey(c, project, "folders")
        return try {
            c.folders(project).also { list ->
                val rows = org.json.JSONArray()
                list.forEach {
                    rows.put(
                        org.json
                            .JSONObject()
                            .put("id", it.id)
                            .put("parent", it.parent)
                            .put("name", it.name)
                    )
                }
                preferences?.edit()?.putString(key, rows.toString())?.apply()
            }
        } catch (e: java.io.IOException) {
            val rows = org.json.JSONArray(preferences?.getString(key, "[]") ?: "[]")
            List(rows.length()) {
                rows.getJSONObject(it).let { f ->
                    CloudFolder(f.getString("id"), f.getString("parent"), f.getString("name"))
                }
            }
        }
    }

    private fun loadDrawings(
        c: GatewayClient,
        project: String,
        folder: String,
    ): List<CloudDrawing> {
        val key = listingKey(c, project, folder)
        return try {
            c.drawings(project, folder).also { list ->
                val rows = org.json.JSONArray()
                list.forEach {
                    rows.put(
                        org.json
                            .JSONObject()
                            .put("id", it.id)
                            .put("version", it.version)
                            .put("name", it.name)
                            .put("size", it.size)
                    )
                }
                preferences?.edit()?.putString(key, rows.toString())?.apply()
            }
        } catch (e: java.io.IOException) {
            val rows = org.json.JSONArray(preferences?.getString(key, "[]") ?: "[]")
            List(rows.length()) {
                    rows.getJSONObject(it).let { d ->
                        CloudDrawing(
                            d.getString("id"),
                            d.getString("version"),
                            d.getString("name"),
                            d.getLong("size"),
                        )
                    }
                }
                .filter { d -> syncContext?.let { DrawingSync(it).cached(project, d.id) } != null }
        }
    }

    private suspend fun selectProject(p: CloudProject, restoreFolder: Boolean = false) {
        val c = client ?: error(ui("Önce giriş yapın."))
        offlineChanges.clear()
        folderChanges.clear()
        offlineSelection = false
        project = p
        path = emptyList()
        folders = emptyList()
        drawings = emptyList()
        val f = withContext(Dispatchers.IO) { loadFolders(c, p.id) }
        val saved =
            if (restoreFolder) preferences?.getString(listingKey(c, p.id, "path"), null) else null
        val restored = cloudFolderPath(f, saved)
        val d =
            withContext(Dispatchers.IO) {
                loadDrawings(c, p.id, restored.lastOrNull()?.id ?: "root")
            }
        path = restored
        folders = f
        drawings = d
        preferences?.edit()?.putString(projectKey(c), p.id)?.apply()
    }

    private suspend fun selectInitialProject() {
        val c = client ?: return
        val selected = initialCloudProject(projects, preferences?.getString(projectKey(c), null))
        if (selected != null) selectProject(selected, restoreFolder = true)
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
                        if (selected) sync.set(c.accountId, p.id, folder, true)
                        try {
                            sync.apply(c, p.id, folder, selected)
                            sync.recordResult(c.accountId, p.id, folder)
                        } catch (e: Exception) {
                            sync.recordResult(
                                c.accountId,
                                p.id,
                                folder,
                                e.message ?: ui("Klasör eşitlenemedi."),
                            )
                            throw e
                        }
                        if (!selected) sync.set(c.accountId, p.id, folder, false)
                    }
                    folderChanges.remove(folder)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is GatewayFailure && e.status == 401) throw e
                    failures +=
                        "${folders.find { it.id == folder }?.name ?: "Klasör"}: ${e.message}"
                }
            }
            for ((drawing, folder, selected) in changes) {
                try {
                    withContext(Dispatchers.IO) {
                        val sync = DrawingSync(context)
                        if (!selected) sync.stopOffline(p.id, drawing.id)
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
                    failures += "${drawing.name}: ${e.message ?: "İşlem tamamlanamadı."}"
                }
            }
            updateStates()
            offlineSelection = failures.isNotEmpty()
            if (failures.isNotEmpty()) error = failures.joinToString("\n")
        }
    }

    var openingName by mutableStateOf("")
        private set

    var user by mutableStateOf("")
        private set

    var busy by mutableStateOf(false)
        private set

    var error by mutableStateOf("")
        private set

    var progress by mutableStateOf(-1)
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
                        choicesError = e.message ?: ui("Seçenekler alınamadı.")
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

    private var job: Job? = null

    private fun run(action: suspend () -> Unit) {
        if (busy) return
        job =
            scope.launch {
                busy = true
                error = ""
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error =
                        when (e) {
                            is java.net.UnknownHostException ->
                                ui("Sunucu bulunamadı. Adresi ve bağlantını kontrol et.")
                            is java.net.SocketTimeoutException ->
                                ui("Sunucu yanıtı zaman aşımına uğradı. Yeniden deneyebilirsin.")
                            else -> e.message ?: ui("Bağlantı kurulamadı.")
                        }
                    if (e is GatewayFailure && e.status == 401) {
                        sessions?.clear()
                        clearChoices()
                        client = null
                        user = ""
                        project = null
                        path = emptyList()
                        drawings = emptyList()
                        folders = emptyList()
                        projects = emptyList()
                    }
                } finally {
                    busy = false
                    progress = -1
                    openingName = ""
                }
            }
    }

    fun restore() = run {
        val saved = withContext(Dispatchers.IO) { sessions?.load() } ?: return@run
        val candidate = GatewayClient(CLOUD_ORIGIN)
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
        val list =
            if (offline) cachedProjects(candidate)
            else
                withContext(Dispatchers.IO) { candidate.projects() }
                    .also { rememberProjects(candidate, it) }
        if (!offline) withContext(Dispatchers.IO) { sessions?.save(candidate.sessionSnapshot()) }
        client = candidate
        user = name
        projects = list
        syncContext?.let { DrawingSync.schedule(it) }
    }

    fun login(server: String, username: String, password: String, onSuccess: () -> Unit) = run {
        val candidate = GatewayClient(server)
        try {
            val name = withContext(Dispatchers.IO) { candidate.login(username, password) }
            val list = withContext(Dispatchers.IO) { candidate.projects() }
            rememberProjects(candidate, list)
            withContext(Dispatchers.IO) { sessions?.save(candidate.sessionSnapshot()) }
            clearChoices()
            client = candidate
            user = name
            projects = list
            project = null
            path = emptyList()
            onSuccess()
        } catch (e: Exception) {
            withContext(Dispatchers.IO) { runCatching { candidate.logout() } }
            throw e
        }
        syncContext?.let { DrawingSync.schedule(it) }
    }

    fun logout(onDone: () -> Unit) = run {
        sessions?.clear()
        try {
            withContext(Dispatchers.IO) { client?.logout() }
        } finally {
            clearChoices()
            client = null
            user = ""
            projects = emptyList()
            project = null
            path = emptyList()
            folders = emptyList()
            drawings = emptyList()
            onDone()
        }
    }

    private fun rememberFolder() {
        val c = client ?: return
        val p = project ?: return
        preferences?.edit()?.putString(listingKey(c, p.id, "path"), path.lastOrNull()?.id)?.apply()
    }

    fun choose(p: CloudProject) = run { selectProject(p) }

    fun enter(folder: CloudFolder) = run {
        val d = withContext(Dispatchers.IO) { loadDrawings(client!!, project!!.id, folder.id) }
        path = path + folder
        rememberFolder()
        drawings = d
    }

    fun back(): Boolean {
        if (busy) return true
        if (project == null) return false
        if (path.isEmpty()) {
            if (project != null) {
                project = null
                drawings = emptyList()
                folders = emptyList()
                return true
            }
            return false
        }
        run {
            val next = path.dropLast(1)
            val d =
                withContext(Dispatchers.IO) {
                    loadDrawings(client!!, project!!.id, next.lastOrNull()?.id ?: "root")
                }
            path = next
            rememberFolder()
            drawings = d
        }
        return true
    }

    fun refresh() {
        project?.let { p ->
            run {
                val c = client ?: error(ui("Önce giriş yapın."))
                val f = withContext(Dispatchers.IO) { loadFolders(c, p.id) }
                val d =
                    withContext(Dispatchers.IO) {
                        loadDrawings(c, p.id, path.lastOrNull()?.id ?: "root")
                    }
                folders = f
                drawings = d
            }
        }
            ?: run {
                projects = withContext(Dispatchers.IO) { client!!.projects() }
                rememberProjects(client!!, projects)
                syncContext?.let { DrawingSync.schedule(it) }
            }
    }

    fun open(d: CloudDrawing, onOpen: (android.net.Uri, String) -> Unit) = run {
        val cached =
            withContext(Dispatchers.IO) {
                project?.let { p -> syncContext?.let { DrawingSync(it).cached(p.id, d.id) } }
            }
        if (cached != null) {
            drawingProject = project
            onOpen(cached, d.name)
            syncContext?.let { DrawingSync.schedule(it) }
            return@run
        }
        openingName = d.name
        val c = client ?: error(ui("Önce giriş yapın."))
        val p = project ?: error(ui("Proje seçin."))
        val result =
            withContext(Dispatchers.IO) {
                // Temporary input is isolated per request, never derived from a server path.
                val dir = File(cache, "cloud-input").apply { mkdirs() }
                val target = File.createTempFile("drawing-", ".dwg", dir)
                try {
                    c.download(p.id, d, target) { value -> scope.launch { progress = value } }
                } catch (e: Exception) {
                    target.delete()
                    throw e
                }
            }
        drawingProject = p
        val uri =
            withContext(Dispatchers.IO) {
                if (syncContext != null) {
                    try {
                        DrawingSync(syncContext)
                            .bind(c, p.id, d, result, path.lastOrNull()?.id ?: "root")
                    } finally {
                        result.delete()
                        CadTextGlyphs.sidecar(result).delete()
                    }
                } else error(ui("Kalıcı dosya deposu hazır değil. Yeniden deneyin."))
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
                Column {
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
                    } else
                        Text(
                            ui(
                                "Hesap açmak için şirket yöneticinizden davet isteyin. Davet bağlantısından kaydınızı tamamlayıp burada giriş yapabilirsiniz."
                            )
                        )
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
                                        GatewayClient(server).requestPasswordReset(email)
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
    var password by remember { mutableStateOf("") }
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
                Image(
                    painterResource(R.drawable.opencadcloud_mark),
                    contentDescription = ui("OpenCadCloud logosu"),
                    modifier = Modifier.size(88.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "OpenCadCloud",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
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
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                val value = password
                password = ""
                state.login(server, username, value, onSuccess)
            },
            enabled = !state.busy && username.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(ui("Giriş yap"))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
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
    LaunchedEffect(state.project, state.client) {
        var tick = 0
        while (isActive) {
            state.updateStates()
            if (tick++ % 15 == 0) state.ensureProject()
            delay(2000)
        }
    }
    BrowserPanes(
        location = "${state.project?.id}:${state.path.lastOrNull()?.id}",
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
                Spacer(Modifier.height(16.dp))
                val children =
                    state.folders.filter { it.parent == (state.path.lastOrNull()?.id ?: "root") }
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

/** Resolve only a complete, acyclic chain from the current authorized folder listing. */
internal fun cloudFolderPath(folders: List<CloudFolder>, leaf: String?): List<CloudFolder> {
    val byId = folders.associateBy { it.id }
    val seen = mutableSetOf<String>()
    val path = mutableListOf<CloudFolder>()
    var id = leaf ?: return emptyList()
    while (id != "root") {
        if (!seen.add(id)) return emptyList()
        val folder = byId[id] ?: return emptyList()
        path.add(0, folder)
        id = folder.parent
    }
    return path
}
