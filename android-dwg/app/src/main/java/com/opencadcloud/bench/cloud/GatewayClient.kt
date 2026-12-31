package com.opencadcloud.bench

import java.io.File
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive

// HttpURLConnection reads can block even after the opening coroutine is cancelled.
private fun Job.disconnectOnCancel(connection: HttpURLConnection) =
    invokeOnCompletion { cause ->
        if (cause != null) Dispatchers.IO.asExecutor().execute { runCatching { connection.disconnect() } }
    }

internal const val CLOUD_ORIGIN = "https://opencadcloud.com"

internal fun validSharePath(path: String): Boolean =
    path.matches(Regex("/(?:[A-Za-z0-9_-]{15}|[A-Za-z0-9_-]{22})")) ||
        path.matches(Regex("/share/(?:[a-f0-9]{32}/)?(?:main|[a-f0-9]{32})/[A-Za-z0-9_-]{43}"))

data class CloudProject(val id: String, val name: String)

data class CloudFolder(val id: String, val parent: String, val name: String)

data class CloudDrawing(
    val id: String,
    val version: String,
    val name: String,
    val size: Long,
    val number: Int? = null,
    val created: Long? = null,
    val folder: String? = null,
)

data class RecordPrincipal(val type: String, val id: String, val label: String)

data class RecordChoices(
    val project: String,
    val fields: Map<String, List<String>>,
    val principals: List<RecordPrincipal>,
    val attachmentCount: Int? = null,
) {
    fun acceptsAttachments(count: Int) = attachmentCount == null || count <= attachmentCount
}

// A pending login must never be persisted as an authenticated session.
class EmailCodeRequired(val challenge: String) : Exception()

class GatewayFailure(val status: Int, message: String) : Exception(message)

/** Shared by the identity client and its workspace clients. Only a saved login can
 * invalidate device state. Unauthenticated attempts have no rejection callback. */
internal class SessionRejection {
    @Volatile var rejected = false
        private set
    private var onRejected: (() -> Unit)? = null

    @Synchronized fun bind(clear: () -> Unit) {
        check(!rejected)
        onRejected = clear
    }

    fun reject() {
        val clear = synchronized(this) {
            val callback = onRejected ?: return
            onRejected = null
            rejected = true
            callback
        }
        // Do not take the session store lock while holding this monitor.
        clear()
    }
}

/** One in-memory cookie jar per login; never installs a process-global cookie handler. */
class GatewayClient(
    origin: String,
    private val transport: (java.net.URL) -> HttpURLConnection = {
        it.openConnection() as HttpURLConnection
    },
) {
    val base =
        URI(origin.trim().trimEnd('/'))
            .also {
                require(
                    it.scheme == "https" &&
                        !it.host.isNullOrBlank() &&
                        it.rawUserInfo == null &&
                        it.rawQuery == null &&
                        it.rawFragment == null &&
                        it.path.orEmpty().isEmpty()
                ) {
                    "Sunucu adresi https://alan-adi biçiminde olmalı."
                }
            }
            .toString()
    private var rejection = SessionRejection()

    internal fun onSessionRejected(clear: () -> Unit) = rejection.bind(clear)

    private fun expiredSession(): GatewayFailure {
        rejection.reject()
        return GatewayFailure(401, "Oturum sona erdi. Yeniden giriş yapın.")
    }

    private var requestWorkspace = ""
    private val workspaceClients = mutableMapOf<String, GatewayClient>()
    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private var expiresAt = Long.MAX_VALUE
    private var csrf = ""
    private var currentUserId = ""
    private var displayName = ""
    val accountId: String
        get() = currentUserId

    private fun connection(
        path: String,
        project: String = "",
        body: JSONObject? = null,
        method: String = "POST",
    ): HttpURLConnection {
        if (rejection.rejected || System.currentTimeMillis() >= expiresAt) throw expiredSession()
        if (':' in project) {
            val workspace = project.substringBefore(':')
            val ident = project.substringAfter(':')
            require(workspace.matches(Regex("[a-f0-9]{32}")))
            val scoped =
                synchronized(workspaceClients) {
                    workspaceClients.getOrPut(workspace) {
                        GatewayClient(base, transport).also { child ->
                            child.rejection = rejection
                            child.restoreSession(sessionSnapshot(), offline = true)
                            val result =
                                JSONObject(
                                    child.text(
                                        "/api/cloud/projects/switch",
                                        body =
                                            JSONObject()
                                                .put("workspace", workspace)
                                                .put("id", ident),
                                    )
                                )
                            child.csrf = result.getString("csrf")
                            child.requestWorkspace = workspace
                        }
                    }
                }
            return scoped.connection(path, ident, body, method)
        }
        require(path.startsWith("/") && !path.startsWith("//"))
        val uri = URI(base + path)
        return transport(uri.toURL()).apply {
            instanceFollowRedirects = false
            connectTimeout = 20000
            readTimeout = 60000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Origin", base)
            if (requestWorkspace.isNotEmpty())
                setRequestProperty("X-OpenCadCloud-Workspace", requestWorkspace)
            setRequestProperty("X-OpenCadCloud-Session", "mobile-15d")
            setRequestProperty("Accept-Language", LocaleSelection.currentCode)
            setRequestProperty("User-Agent", "OpenCadCloud-Android/${BuildConfig.VERSION_NAME}")
            if (project.isNotEmpty()) setRequestProperty("X-OpenCadCloud-Project", project)
            cookies.get(uri, emptyMap()).forEach { (k, v) ->
                setRequestProperty(k, v.joinToString("; "))
            }
            if (body != null) {
                requestMethod = method
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-CSRF-Token", csrf)
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
        }
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 401) rejection.reject()
        cookies.put(c.url.toURI(), c.headerFields.filterKeys { it != null })
        if (code !in 200..299) {
            val raw =
                c.errorStream?.use { String(it.readNBytesCompat(65536), Charsets.UTF_8) }.orEmpty()
            val error = runCatching { JSONObject(raw).optString("error") }.getOrDefault("")
            throw GatewayFailure(
                code,
                error.ifEmpty {
                    when (code) {
                        401 -> "Oturum sona erdi. Yeniden giriş yapın."
                        403 -> "Bu kaynağa erişiminiz yok."
                        in 300..399 ->
                            "Sunucu başka bir adrese yönlendiriyor. Doğrudan HTTPS adresini kullanın."
                        else -> "Sunucu isteği tamamlanamadı ($code)."
                    }
                },
            )
        }
    }

    private fun text(
        path: String,
        project: String = "",
        body: JSONObject? = null,
        method: String = "POST",
        transfer: Job? = null,
        onStatus: ((Int) -> Unit)? = null,
    ): String {
        val c = connection(path, project, body, method)
        val hook = transfer?.disconnectOnCancel(c)
        try {
            transfer?.ensureActive()
            check(c)
            onStatus?.invoke(c.responseCode)
            return c.inputStream.use {
                val bytes = it.readNBytesCompat(8 * 1024 * 1024 + 1)
                require(bytes.size <= 8 * 1024 * 1024) { "Sunucu yanıtı çok büyük." }
                String(bytes, Charsets.UTF_8)
            }
        } finally {
            hook?.dispose()
            c.disconnect()
        }
    }

    private fun refreshCsrf() {
        val html = text("/auth")
        csrf =
            Regex(
                    "<meta\\s+name=[\"']csrf-token[\"']\\s+content=[\"']([^\"']+)",
                    RegexOption.IGNORE_CASE,
                )
                .find(html)
                ?.groupValues
                ?.get(1) ?: error("OpenCadCloud giriş sayfası doğrulanamadı.")
    }

    fun login(
        username: String,
        password: String,
        challenge: String? = null,
        code: String = "",
    ): String {
        val credentials = JSONObject().put("username", username.trim()).put("password", password)
        if (challenge != null) {
            require(challenge.matches(Regex("[0-9a-f]{64}")) && code.matches(Regex("[0-9]{6}")))
            credentials.put("challenge", challenge).put("code", code)
        }
        refreshCsrf()
        var status = 0
        val result = JSONObject(text("/api/auth/login", body = credentials) { status = it })
        if (status == 202 && result.optBoolean("factorRequired")) {
            val pending = result.optString("challenge")
            if (!pending.matches(Regex("[0-9a-f]{64}")))
                throw GatewayFailure(502, ui("Bağlantı kurulamadı."))
            throw EmailCodeRequired(pending)
        }
        if (status != 200 || result.optBoolean("factorRequired") || !result.optBoolean("ok"))
            throw GatewayFailure(502, ui("Bağlantı kurulamadı."))
        val user =
            JSONObject(text("/api/me")).optJSONObject("user") ?: error("Oturum doğrulanamadı.")
        if (user.optBoolean("needsOnboarding"))
            throw GatewayFailure(403, "Önce web uygulamasında hesap kurulumunu tamamlayın.")
        // Login selects the owner workspace. The public sign-in token belongs to the previous scope.
        refreshCsrf()
        expiresAt = System.currentTimeMillis() + 15L * 24 * 60 * 60 * 1000
        currentUserId = user.optString("id")
        displayName = user.optString("name").ifBlank { username }
        return displayName
    }

    fun sessionSnapshot(): String {
        val now = System.currentTimeMillis()
        val items = org.json.JSONArray()
        cookies.cookieStore.cookies
            .filter { !it.hasExpired() }
            .forEach { cookie ->
                items.put(
                    JSONObject()
                        .put("name", cookie.name)
                        .put("value", cookie.value)
                        .put(
                            "until",
                            if (cookie.maxAge < 0) expiresAt
                            else minOf(expiresAt, now + cookie.maxAge * 1000),
                        )
                )
            }
        return JSONObject()
            .put("account", accountId)
            .put("displayName", displayName)
            .put("base", base)
            .put("expires", expiresAt)
            .put("csrf", csrf)
            .put("cookies", items)
            .toString()
    }

    fun restoreSession(snapshot: String, offline: Boolean = false): String {
        val data = JSONObject(snapshot)
        require(data.getString("base") == base)
        expiresAt = data.getLong("expires")
        val now = System.currentTimeMillis()
        if (expiresAt <= now || expiresAt > now + 15L * 24 * 60 * 60 * 1000)
            throw expiredSession()
        csrf = data.getString("csrf")
        val items = data.getJSONArray("cookies")
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val remaining = (minOf(expiresAt, item.getLong("until")) - now) / 1000
            if (remaining > 0)
                cookies.cookieStore.add(
                    URI(base),
                    java.net.HttpCookie(item.getString("name"), item.getString("value")).apply {
                        path = "/"
                        secure = true
                        maxAge = remaining
                        version = 0
                    },
                )
        }
        currentUserId = data.optString("account")
        if (offline) {
            if (currentUserId.isEmpty())
                throw GatewayFailure(
                    401,
                    "Çevrimdışı kullanımdan önce bir kez çevrimiçi giriş yapın.",
                )
            // Old device sessions stored the account ID but no display name.
            displayName = data.optString("displayName")
            return displayName.ifBlank { ui("Hesabım") }
        }
        val user =
            JSONObject(text("/api/me")).optJSONObject("user")
                ?: throw expiredSession()
        if (user.optBoolean("needsOnboarding")) {
            rejection.reject()
            throw GatewayFailure(401, "Hesap kurulumunu tamamlayın.")
        }
        currentUserId = user.getString("id")
        // Tenant CSRF can change after a server restart; refresh without extending the session.
        refreshCsrf()
        displayName = user.optString("name")
        return displayName.ifBlank { ui("Hesabım") }
    }

    fun requestPasswordReset(email: String) {
        refreshCsrf()
        text("/api/auth/forgot", body = JSONObject().put("email", email.trim()))
    }

    fun logout() {
        try {
            if (csrf.isNotEmpty()) text("/api/auth/logout", body = JSONObject())
        } finally {
            cookies.cookieStore.removeAll()
            csrf = ""
        }
    }

    fun shareLink(project: String, fileId: String): String {
        val result =
            JSONObject(
                text(
                    "/api/shares",
                    project,
                    JSONObject()
                        .put("kind", "file")
                        .put("id", fileId)
                        .put("mode", "link")
                        .put("short", true)
                        .put("shortVersion", 2)
                        .put("days", 0),
                )
            )
        val path = result.getString("url")
        require(validSharePath(path)) {
            "Geçersiz paylaşım bağlantısı."
        }
        return base + path
    }

    fun projects(): List<CloudProject> {
        val result =
            try {
                JSONObject(text("/api/library-spaces"))
            } catch (e: GatewayFailure) {
                if (e.status == 404) JSONObject(text("/api/projects")) else throw e
            }
        val a = result.getJSONArray("projects")
        return (0 until a.length())
            .map { a.getJSONObject(it) }
            .filter { !it.optBoolean("archived", false) && it.optInt("archived", 0) == 0 }
            .map {
                val workspace = it.optString("workspace")
                val id = it.getString("id")
                CloudProject(
                    if (workspace.isNotEmpty() && workspace != result.optString("workspace"))
                        "$workspace:$id"
                    else id,
                    it.getString("name"),
                )
            }
    }

    fun folders(project: String): List<CloudFolder> {
        val a = JSONObject(text("/api/folders", project)).getJSONArray("folders")
        return (0 until a.length())
            .map { a.getJSONObject(it) }
            .map {
                CloudFolder(
                    it.getString("id"),
                    if (it.isNull("parent")) "" else it.optString("parent"),
                    it.getString("name"),
                )
            }
    }

    private fun folderFiles(project: String, folder: String) =
        JSONObject(text("/api/files?folder=" + URLEncoder.encode(folder, "UTF-8"), project))
            .getJSONArray("files")

    internal fun syncVersions(project: String, folder: String, wanted: Set<Pair<String, String>>) =
        buildMap<Pair<String, String>, SyncVersion> {
            val files = folderFiles(project, folder)
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                val versions = file.optJSONArray("versions") ?: continue
                for (j in 0 until versions.length()) {
                    val v = versions.getJSONObject(j)
                    val key = file.getString("id") to v.optString("id")
                    if (key in wanted) SyncVersion.fromServer(v)?.let { put(key, it) }
                }
            }
        }

    // Some servers return only an ID on the lightweight head endpoint. Supplement just the
    // actual new version, never borrow the current head's date if another edit raced the pull.
    internal fun versionDetails(project: String, drawing: CloudDrawing): CloudDrawing {
        val folder = drawing.folder ?: return drawing
        if (drawing.number != null && drawing.created != null) return drawing
        val key = drawing.id to drawing.version
        val version = runCatching { syncVersions(project, folder, setOf(key))[key] }
            .getOrNull() ?: return drawing
        return drawing.copy(number = version.number ?: drawing.number, created = version.created)
    }

    internal fun markupVersions(project: String, file: String?, name: String): List<CloudDrawing> {
        val folder = if (file == null) "root" else {
            require(file.matches(Regex("[a-f0-9]{32}")))
            JSONObject(text("/api/file-sync/$file", project)).getString("folder")
        }
        val files = folderFiles(project, folder)
        val entry = (0 until files.length()).map(files::getJSONObject).singleOrNull {
            if (file != null) it.getString("id") == file else it.getString("name").equals(name, true)
        } ?: return emptyList()
        val versions = entry.getJSONArray("versions")
        return List(versions.length()) { index ->
            val v = versions.getJSONObject(index)
            CloudDrawing(entry.getString("id"), v.getString("id"), entry.getString("name"),
                v.getLong("size"), v.getInt("number"))
        }.sortedByDescending { it.number }
    }

    fun drawings(project: String, folder: String): List<CloudDrawing> {
        val a = folderFiles(project, folder)
        return (0 until a.length())
            .map { a.getJSONObject(it) }
            .filter { it.getString("name").endsWith(".dwg", true) }
            .mapNotNull { f ->
                val v = f.optJSONArray("versions")?.optJSONObject(0) ?: return@mapNotNull null
                CloudDrawing(
                    f.getString("id"),
                    v.getString("id"),
                    f.getString("name"),
                    v.optLong("size"),
                    v.optInt("number").takeIf { it > 0 },
                    SyncVersion.fromServer(v)?.created,
                    folder,
                )
            }
    }

    fun notePeople(): List<RecordPrincipal> {
        val a = JSONObject(text("/api/directory")).getJSONArray("users")
        return (0 until a.length())
            .map { a.getJSONObject(it) }
            .filter { it.getString("id") != currentUserId }
            .map { RecordPrincipal("user", it.getString("id"), it.getString("name")) }
    }

    fun recordChoices(project: String): RecordChoices {
        require(project.isNotBlank()) { "Proje seçin." }
        val settings = JSONObject(text("/api/project-options", project))
        val options = settings.getJSONObject("options")
        val fields =
            listOf("company", "type", "location").associateWith { key ->
                val a = options.optJSONArray(key)
                if (a == null) emptyList()
                else (0 until a.length()).map { a.getString(it) }.distinct()
            }
        val directory = JSONObject(text("/api/directory", project))
        val principals = mutableListOf<RecordPrincipal>()
        directory.getJSONArray("users").let { a ->
            for (i in 0 until a.length()) {
                val u = a.getJSONObject(i)
                principals.add(RecordPrincipal("user", u.getString("id"), u.getString("name")))
            }
        }
        for (type in listOf("company", "role")) {
            val a = directory.getJSONArray(if (type == "company") "companies" else "roles")
            for (i in 0 until a.length()) {
                val id = a.getString(i)
                principals.add(
                    RecordPrincipal(
                        type,
                        id,
                        if (type == "role")
                            directory.optJSONObject("roleLabels")?.optString(id, id) ?: id
                        else id,
                    )
                )
            }
        }
        return RecordChoices(project, fields, principals,
            settings.optJSONObject("limits")?.optInt("attachmentCount")?.takeIf { it > 0 })
    }

    internal fun drawingMapping(project: String, version: String): JSONObject {
        require(version.matches(Regex("[a-zA-Z0-9-]+")))
        return JSONObject(text("/api/versions/$version/cad", project))
    }

    fun createRecord(
        kind: String,
        project: String,
        fields: Map<String, String>,
        allowed: () -> Boolean = { true },
    ): JSONObject {
        fun checkSession() = check(allowed()) { "Senkronizasyon bekleniyor" }
        checkSession()
        val payload = recordPayload(fields)
        fields["_requestId"]?.let { payload.put("requestId", it) }
        val version = fields["_version"].orEmpty()
        if (version.isNotBlank() && fields.containsKey("_pinX")) {
            require(version.matches(Regex("[a-zA-Z0-9-]+")))
            val mapping = drawingMapping(project, version)
            val pin = recordPin(fields, mapping).put("versionId", version)
            recordCamera(fields)?.let { pin.put("dwgView",it) }
            checkSession()
            if (kind == "Görev")
                return JSONObject(text("/api/tasks", project, payload.put("pin", pin)))
            pin.optJSONObject("dwgView")?.let { payload.put("dwgView",it) }
            payload.remove("requestId")
            val path = "/api/versions/$version/issues"
            val snapshot = JSONObject(text(path, project))
            val items = snapshot.getJSONArray("issues")
            val id = fields["_remoteId"] ?: error("Kayıt kimliği eksik.")
            for (i in 0 until items.length()) if (items.getJSONObject(i).optString("id") == id)
                return items.getJSONObject(i)
            payload
                .put("id", id)
                .put("x", pin.getDouble("x"))
                .put("y", pin.getDouble("y"))
                .put("page", 1)
                .put("fileVersion", fields["_fileVersion"])
                .put("events", org.json.JSONArray())
            checkSession()
            text(
                path,
                project,
                JSONObject()
                    .put("revision", snapshot.getInt("revision"))
                    .put("issues", items.put(payload)),
                "PUT",
            )
            checkSession()
            return readRecord(kind, project, id, version)
        }
        checkSession()
        return if (kind == "Görev") JSONObject(text("/api/tasks", project, payload))
        else JSONObject(text("/api/standalone-issues", project, payload)).getJSONObject("item")
    }

    fun readRecord(kind: String, project: String, id: String, version: String = ""): JSONObject {
        require(id.matches(Regex("[a-zA-Z0-9-]+")))
        require(version.isEmpty() || version.matches(Regex("[a-zA-Z0-9-]+")))
        if (kind != "Görev")
            return JSONObject(
                    text(
                        if (version.isBlank()) "/api/standalone-issues/$id"
                        else "/api/versions/$version/issues",
                        project,
                    )
                )
                .getJSONArray("issues")
                .let { items ->
                    (0 until items.length())
                        .map { items.getJSONObject(it) }
                        .first { it.optString("id") == id }
                }
        val items = JSONObject(text("/api/tasks", project)).getJSONArray("tasks")
        return (0 until items.length())
            .map { items.getJSONObject(it) }
            .firstOrNull { it.optString("id") == id } ?: error("Görev sunucuda bulunamadı.")
    }

    internal fun listRecords(kind: String, project: String, drawingVersion: String? = null): List<LocalRecord> {
        require(drawingVersion == null || drawingVersion.matches(Regex("[a-zA-Z0-9-]+")))
        val key = if (kind == "Görev") "tasks" else "issues"
        val items =
            JSONObject(text(when {
                kind == "Görev" -> "/api/tasks"
                drawingVersion != null -> "/api/versions/$drawingVersion/issues"
                else -> "/api/all-issues"
            },project))
                .getJSONArray(key)
        return (0 until items.length()).mapNotNull { index ->
            val item = items.getJSONObject(index)
            if (drawingVersion != null) {
                if (kind == "Görev" && item.optJSONObject("pin")?.optString("versionId") != drawingVersion)
                    return@mapNotNull null
                if (kind != "Görev") item.put("versionId",drawingVersion).put("drawingName","Drawing.dwg")
            }
            val id = item.getString("id")
            val fields =
                mapOf(
                    "_project" to project,
                    "Başlık" to item.optString("title"),
                    "Açıklama" to item.optString("description"),
                ) + cloudPinFields(item)
            LocalRecord(
                "remote:$project:$id",
                kind,
                fields,
                accountId,
                id,
                item.optString("number"),
                "synced",
            )
        }
    }

    fun appendRecordEvent(
        kind: String,
        project: String,
        id: String,
        message: String,
        version: String = "",
        requestId: String = java.util.UUID.randomUUID().toString().replace("-", ""),
        attachments: List<JSONObject> = emptyList(),
    ) {
        require(id.matches(Regex("[a-zA-Z0-9-]+")))
        require(message.isNotBlank() || attachments.isNotEmpty())
        require(version.isEmpty() || version.matches(Regex("[a-zA-Z0-9-]+")))
        text(
            if (kind == "Görev") "/api/tasks/$id"
            else if (version.isBlank()) "/api/standalone-issues/$id"
            else "/api/versions/$version/issues/$id",
            project,
            JSONObject()
                .put("event", JSONObject().put("text", message.trim()).put("requestId", requestId).apply {
                    if (attachments.isNotEmpty()) put("attachments", org.json.JSONArray(attachments))
                }),
            "PATCH",
        )
    }

    fun uploadRecordAttachment(
        kind: String,
        project: String,
        id: String,
        name: String,
        bytes: ByteArray,
        version: String = "",
    ): JSONObject =
        JSONObject(
            text(
                "/api/attachments",
                project,
                JSONObject()
                    .put("scope", if (kind == "Görev") "task" else "issue")
                    .put("resource", id)
                    .put("version", version)
                    .put("name", name)
                    .put("data", java.util.Base64.getEncoder().encodeToString(bytes)),
            )
        )

    fun appendRecordAttachment(
        kind: String,
        project: String,
        id: String,
        attachment: JSONObject,
        version: String = "",
    ) {
        text(
            if (kind == "Görev") "/api/tasks/$id"
            else if (version.isBlank()) "/api/standalone-issues/$id"
            else "/api/versions/$version/issues/$id",
            project,
            JSONObject().put("appendAttachments", org.json.JSONArray().put(attachment)),
            "PATCH",
        )
    }

    fun syncHead(project: String, file: String): CloudDrawing {
        require(file.matches(Regex("[a-f0-9]{32}")))
        val c = connection("/api/file-sync/$file", project)
        val item = try {
            c.connectTimeout = 3500
            c.readTimeout = 5000
            check(c)
            JSONObject(c.inputStream.use { String(it.readNBytesCompat(65536), Charsets.UTF_8) })
        } finally {
            c.disconnect()
        }
        require(item.getString("id") == file)
        return CloudDrawing(
            item.getString("id"),
            item.getString("version"),
            item.getString("name"),
            item.getLong("size"),
            item.optInt("number").takeIf { it > 0 },
            SyncVersion.fromServer(item)?.created,
            item.optString("folder").takeIf { it.isNotBlank() },
        )
    }

    fun downloadAttachment(project: String, id: String, target: File, thumbnail: Boolean = false) {
        require(id.matches(Regex("[a-f0-9]{32}")))
        val suffix = if (thumbnail) "/thumbnail" else ""
        val c = connection("/api/attachments/$id$suffix", project).apply { setRequestProperty("Accept","*/*") }
        try {
            check(c)
            target.outputStream().use { out ->
                c.inputStream.use { input -> AttachmentCopy.copy(input, out) }
            }
            check(target.length() > 0)
        } catch (e: Exception) {
            target.delete()
            throw e
        } finally {
            c.disconnect()
        }
    }

    fun attachmentLimit(project: String): Long =
        JSONObject(text("/api/project-options", project)).getLong("attachmentLimitMB") * 1024 * 1024

    private fun moderationDirectory(project: String, path: String): List<RecordPrincipal> {
        require(project.isNotBlank())
        val users = JSONObject(text(path, project)).getJSONArray("users")
        return (0 until users.length()).mapNotNull { index ->
            val row = users.getJSONObject(index)
            if (path == "/api/directory" && row.optBoolean("blockedByMe")) return@mapNotNull null
            val id = row.getString("id")
            RecordPrincipal("user", id, row.optString("name").ifBlank { id })
        }.filter { it.id.isNotBlank() && it.id != accountId }.distinctBy { it.id }
    }

    internal fun moderationUsers(project: String) = moderationDirectory(project, "/api/directory")

    internal fun blockedUsers(project: String) = moderationDirectory(project, "/api/chat-blocks")

    internal fun setUserBlocked(project: String, user: String, blocked: Boolean) {
        require(project.isNotBlank() && user.isNotBlank() && user != accountId)
        val body = JSONObject().put("user", user).put("blocked", blocked)
        check(JSONObject(text("/api/chat-blocks", project, body)).getBoolean("ok"))
    }

    internal fun reportContent(
        project: String, kind: String, target: String, reason: String,
        version: String = "", parent: String = "", resource: String = "",
    ) {
        require(project.isNotBlank() && target.isNotBlank() && reason.trim().length in 1..1000)
        val body = JSONObject().put("kind", kind).put("target", target).put("reason", reason.trim())
        if (version.isNotBlank()) body.put("version", version)
        if (parent.isNotBlank()) body.put("parent", parent)
        if (resource.isNotBlank()) body.put("resource", resource)
        check(JSONObject(text("/api/chat-reports", project, body)).getString("id").isNotBlank())
    }

    internal fun photoDirectory(project: String): List<PhotoRecipient> =
        photoRecipients(JSONObject(text("/api/directory", project)), accountId)

    internal fun photoTransport(): PhotoTransport =
        GatewayPhotoTransport(
            manifestText = { path, project -> text(path, project) },
            request = { path, project, upload ->
                val request = connection(path, project)
                if (upload) {
                    // connection() selects or switches the workspace before its token is read.
                    val token = if (':' in project) {
                        synchronized(workspaceClients) {
                            workspaceClients.getValue(project.substringBefore(':')).csrf
                        }
                    } else csrf
                    request.setRequestProperty("X-CSRF-Token", token)
                }
                request
            },
            checkResponse = ::check,
        )

    internal fun sendPhotos(project: String, peer: String, files: List<File>, allowed: () -> Boolean) {
        require(peer.isNotBlank() && peer != accountId && files.isNotEmpty())
        check(allowed())
        val channel = JSONObject(text("/api/direct-channels", project, JSONObject().put("user", peer)))
            .getString("id")
        val attachments = org.json.JSONArray()
        files.forEachIndexed { index, file ->
            val metadata = uploadAttachment(
                "channel", project, channel, "Foto-${index + 1}.jpg", file, "", allowed,
            )
            attachments.put(JSONObject().put("id", metadata.getString("id")))
        }
        check(allowed())
        val message = JSONObject().put("channel", channel).put("attachments", attachments)
        JSONObject(text("/api/messages", project, message)).get("id")
    }

    fun uploadRecordAttachment(
        kind: String,
        project: String,
        id: String,
        name: String,
        source: File,
        version: String = "",
        beforeCommit: () -> Unit = {},
        allowed: () -> Boolean = { true },
    ): JSONObject = uploadAttachment(
        if (kind == "Görev") "task" else "issue", project, id, name, source, version, allowed, beforeCommit,
    )

    private fun awaitUploadSlot(project: String, ticket: String, checkCancelled: () -> Unit) {
        repeat(60) { attempt ->
            checkCancelled()
            val status = JSONObject(text("/api/upload-queue/$ticket", project)).getString("status")
            if (status == "ready") return
            if (attempt < 59) Thread.sleep(1000)
        }
        error("Yükleme sırası bekleniyor.")
    }

    private fun uploadAttachment(
        scope: String,
        project: String,
        id: String,
        name: String,
        source: File,
        version: String,
        allowed: () -> Boolean,
        beforeCommit: () -> Unit = {},
    ): JSONObject {
        fun checkTransfer() = check(allowed()) { "Senkronizasyon bekleniyor" }
        checkTransfer()
        val body =
            JSONObject()
                .put("kind", "attachment")
                .put("scope", scope)
                .put("resource", id)
                .put("version", version)
                .put("name", name)
                .put("size", source.length())
        val ticket = JSONObject(text("/api/upload-queue", project, body)).getString("id")
        try {
            awaitUploadSlot(project, ticket, ::checkTransfer)
            checkTransfer()
            val c = connection("/api/attachments/binary", project)
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setRequestProperty(
                    "X-CSRF-Token",
                    if (':' in project) workspaceClients.getValue(project.substringBefore(':')).csrf
                    else csrf,
                )
                c.setRequestProperty("X-Upload-Ticket", ticket)
                var remaining = source.length()
                c.setFixedLengthStreamingMode(remaining)
                checkTransfer()
                if (remaining == 0L) beforeCommit()
                c.outputStream.use { out ->
                    source.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            checkTransfer()
                            // The server can commit only a complete fixed-length body.
                            remaining -= count
                            check(remaining >= 0)
                            if (remaining == 0L) {
                                beforeCommit()
                                checkTransfer()
                            }
                            out.write(buffer, 0, count)
                        }
                    }
                }
                check(c)
                return JSONObject(
                    c.inputStream.use { String(it.readNBytesCompat(65536), Charsets.UTF_8) }
                )
            } finally {
                c.disconnect()
            }
        } finally {
            if (allowed()) runCatching { text("/api/upload-queue/$ticket", project, JSONObject(), "DELETE") }
        }
    }

    fun uploadDrawing(
        project: String,
        source: File,
        metadata: JSONObject,
        progress: (Int) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): JSONObject {
        fun checkCancelled() {
            if (cancelled()) throw java.io.InterruptedIOException("Yükleme durduruldu.")
        }
        checkCancelled()
        val operation = metadata.getString("operation")
        require(operation.matches(Regex("[a-f0-9]{32}")))
        try {
            return JSONObject(text("/api/file-sync/operations/$operation", project))
        } catch (e: GatewayFailure) {
            if (e.status != 404) throw e
        }
        val body = JSONObject(metadata.toString()).put("kind", "file").put("size", source.length())
        if (body.has("baseVersion")) body.put("delta", "blocks1")
        try {
            return uploadRevision(project, source, body, ::checkCancelled, progress)
        } catch (failure: GatewayFailure) {
            if (failure.status != 422 || !body.has("delta")) throw failure
            body.remove("delta")
            checkCancelled()
            return uploadRevision(project, source, body, ::checkCancelled, progress)
        }
    }

    private fun uploadRevision(
        project: String, source: File, body: JSONObject,
        checkCancelled: () -> Unit, progress: (Int) -> Unit,
    ): JSONObject {
        checkCancelled()
        val admission = JSONObject(text("/api/upload-queue", project, body))
        val ticket = admission.getString("id")
        try {
            awaitUploadSlot(project, ticket, checkCancelled)
            checkCancelled()
            val c = connection("/api/files/binary", project)
            try {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setRequestProperty(
                    "X-CSRF-Token",
                    if (':' in project) workspaceClients.getValue(project.substringBefore(':')).csrf
                    else csrf,
                )
                c.setRequestProperty("X-Upload-Ticket", ticket)
                val delta = admission.optJSONArray("blocks1")?.takeIf {
                    body.has("delta") && it.length() in 1..1024
                }?.let { hashes ->
                    DrawingDelta.plan(source, List(hashes.length()) { hashes.getString(it) }, checkCancelled)
                }
                if (delta != null) c.setRequestProperty("X-DWG-Delta", "blocks1")
                c.setFixedLengthStreamingMode(delta?.wireSize ?: source.length())
                c.outputStream.use { out ->
                    if (delta != null) {
                        delta.write(source, out, checkCancelled, progress)
                        return@use
                    }
                    source.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        var sent = 0L
                        progress(0)
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            sent += count
                            progress(
                                (sent * 100 / source.length().coerceAtLeast(1))
                                    .toInt()
                                    .coerceAtMost(99)
                            )
                        }
                    }
                }
                check(c)
                return JSONObject(
                    c.inputStream.use { String(it.readNBytesCompat(65536), Charsets.UTF_8) }
                )
            } finally {
                c.disconnect()
            }
        } finally {
            runCatching { text("/api/upload-queue/$ticket", project, JSONObject(), "DELETE") }
        }
    }

    fun download(
        project: String,
        drawing: CloudDrawing,
        target: File,
        onBytes: ((Long) -> Unit)? = null,
        transfer: Job? = null,
        progress: (Int) -> Unit,
    ): File {
        downloadIfChanged(project, drawing, target, null, onBytes, transfer, progress)
        return target
    }

    /** A null result means the server confirmed that the local DWG is current. */
    internal fun downloadIfChanged(
        project: String,
        drawing: CloudDrawing,
        target: File,
        localHash: String?,
        onBytes: ((Long) -> Unit)? = null,
        transfer: Job? = null,
        progress: (Int) -> Unit,
    ): File? {
        require(drawing.version.matches(Regex("[a-zA-Z0-9-]+")))
        val c = connection("/api/versions/${drawing.version}/original", project)
        val expected = drawing.size.takeIf { it > 0 }
        c.setRequestProperty("Accept-Encoding", if (expected != null) "gzip" else "identity")
        val tags = localHash?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let {
            listOf("W/\"$it-gzip\"", "W/\"$it-identity\"")
        }
        if (tags != null) {
            c.setRequestProperty("If-None-Match", tags.joinToString(", "))
            c.connectTimeout = 5000
            c.readTimeout = 15000
        }
        val temp = File(target.path + ".part")
        val hook = transfer?.disconnectOnCancel(c)
        try {
            transfer?.ensureActive()
            if (tags != null && c.responseCode == 304) {
                check(c.getHeaderField("ETag") in tags)
                return null
            }
            check(c)
            val length = c.contentLengthLong
            val encoding =
                c.headerFields.entries
                    .firstOrNull { it.key.equals("Content-Encoding", true) }
                    ?.value
                    ?.firstOrNull()
                    ?.lowercase()
                    .orEmpty()
            require(encoding in listOf("", "identity", "gzip")) {
                "Desteklenmeyen dosya sıkıştırması."
            }
            // Content-Length describes the wire bytes, not the expanded gzip payload.
            val decodedLength = if (encoding == "gzip") {
                requireNotNull(expected) { "DWG boyutu bilinmiyor." }
            } else {
                require(expected == null || length < 0 || length == expected) { "İndirme tamamlanamadı." }
                expected ?: length.takeIf { it >= 0 }
            }
            var transferred = 0L
            var last = -2
            val wire =
                object : java.io.FilterInputStream(c.inputStream) {
                    override fun read(): Int = super.read().also { if (it >= 0) transferred++ }

                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        `in`.read(b, off, len).also { if (it > 0) transferred += it }
                }
            wire.use { raw ->
                val input =
                    if (encoding == "gzip") java.util.zip.GZIPInputStream(raw, 65536) else raw
                input.use { decoded ->
                    temp.outputStream().use { out ->
                        copyDrawing(decoded, out, decodedLength, temp) {
                            // Count HTTP body bytes before gzip expansion, independently of Content-Length.
                            transfer?.ensureActive()
                            onBytes?.invoke(transferred)
                            val p =
                                if (length > 0) (transferred * 100 / length).toInt().coerceIn(0, 99)
                                else -1
                            if (p != last) {
                                progress(p)
                                last = p
                            }
                        }
                    }
                }
            }
            require(length < 0 || transferred == length) { "İndirme tamamlanamadı." }
            val signature =
                temp.inputStream().use { String(it.readNBytesCompat(6), Charsets.US_ASCII) }
            require(signature.startsWith("AC10") || signature.startsWith("AC1.")) {
                "Sunucu geçerli bir DWG göndermedi."
            }
            if (decodedLength != null) check(temp.length() == decodedLength) { "İndirme tamamlanamadı." }
            transfer?.ensureActive()
            check(temp.renameTo(target)) { "İndirilen dosya kaydedilemedi." }
            // Optional rendering metadata uses the same authenticated version and project ACL.
            CadTextGlyphs.sidecar(target).delete()
            try {
                val mapping = JSONObject(text("/api/versions/${drawing.version}/cad", project, transfer = transfer))
                mapping.optJSONObject("display")?.let { CadTextGlyphs.save(target, it) }
            } catch (_: Exception) {
                /* Keep the original usable with the bundled fallback font. */
            }
            transfer?.ensureActive()
            progress(100)
            return target
        } finally {
            hook?.dispose()
            temp.delete()
            c.disconnect()
        }
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

internal fun recordPayload(fields: Map<String, String>): JSONObject {
    val assignments = org.json.JSONArray(fields["_assignments"] ?: "[]")
    require(assignments.length() == 1) { "Bir kişi, rol veya şirket atayın." }
    val result =
        JSONObject()
            .put("title", fields["Başlık"].orEmpty())
            .put("state", "open")
            .put("assignments", assignments)
    mapOf(
            "Açıklama" to "description",
            "Şirket" to "company",
            "Tür" to "type",
            "Konum" to "location",
            "Konum ayrıntıları" to "locationDetails",
            "Başlangıç tarihi" to "startDate",
            "Son tarih" to "due",
        )
        .forEach { (local, remote) -> result.put(remote, fields[local].orEmpty()) }
    result.put(
        "priority",
        mapOf("Düşük" to "low", "Orta" to "medium", "Yüksek" to "high", "Acil" to "urgent")[
            fields["Öncelik"]] ?: "",
    )
    return result
}

internal fun recordPin(fields: Map<String, String>, mapping: JSONObject): JSONObject {
    val frame = fields.getValue("_frame").split(":").map(String::toDouble)
    require(frame.size == 3 && frame.all { it.isFinite() } && frame[2] > 0) { "Çizim koordinat bilgisi geçersiz." }
    val worldX = frame[0] + fields.getValue("_pinX").toDouble() * frame[2]
    val worldY = frame[1] + fields.getValue("_pinY").toDouble() * frame[2]
    val x =
        (worldX * mapping.getDouble("sx") + mapping.getDouble("ox")) / mapping.getDouble("width")
    val y =
        (worldY * mapping.getDouble("sy") + mapping.getDouble("oy")) / mapping.getDouble("height")
    require(x.isFinite() && y.isFinite() && x in 0.0..1.0 && y in 0.0..1.0) {
        "Konum çizim sınırları dışında."
    }
    return JSONObject().put("x", x).put("y", y).put("page", 1)
}
