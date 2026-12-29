package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject

internal interface TransferNetwork {
    fun requireWifi()
    fun requireCellular()
    fun copyFixture(target: File)
    fun useCellular(context: Context)
    fun resume(context: Context)
    fun restoreWifi()
    fun record(drawingBytes: Long, attachmentBytes: Int)
}

/** Runs on the instrumentation thread. No real transport, JobScheduler or user data. */
internal fun checkCloudTransfers(target: Context, phone: TransferNetwork? = null,
                                 recoveryOnly: Boolean = false, shareOnly: Boolean = false) {
    val prefix = "transfer-check-${UUID.randomUUID()}"
    val root = File(target.cacheDir, prefix)
    val stores = mutableSetOf<String>()
    val sandbox = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir() = root
        override fun getFilesDir() = root
        override fun getCacheDir() = root
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
    }
    check(root.mkdirs())
    try {
        val checks = CloudTransferChecks(sandbox, phone)
        when {
            shareOnly -> checks.shareRetry()
            recoveryOnly -> checks.recoveryIdentity()
            phone == null -> checks.run()
            else -> checks.runHandover(phone)
        }
    } finally {
        stores.forEach { target.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

private class CloudTransferChecks(private val context: Context, private val phone: TransferNetwork?) {
    private val replies = ArrayDeque<Reply>()
    private val requests = mutableListOf<Request>()
    private val client = GatewayClient("https://transfer.invalid") { url ->
        phone?.requireWifi()
        if (replies.isEmpty()) throw AssertionError("Unexpected request: ${url.file}")
        Request(url, replies.removeFirst()).also(requests::add)
    }
    private val project = "project"
    private val owner = "transfer-owner"
    private val id = "c".repeat(32)
    private val local = File(context.filesDir, "test.dwg")
    private val uri = Uri.fromFile(local)
    private var online = false
    private val sessions = CloudSessionStore(context)
    private fun snapshot(user: String) = JSONObject().put("account", user).put("base", client.base)
        .put("expires", System.currentTimeMillis() + 600_000).put("csrf", "test")
        .put("cookies", JSONArray()).toString()
    private fun store() = DrawingSync(context, scheduleWork = {}, networkAllowed = { online })
    private val sync = if (phone == null) {
        DrawingSync(context, scheduleWork = {}, networkAllowed = { online }, publish = ::publishAndReadIndex)
    } else DrawingSync(context, scheduleWork = {})
    private var reopening: FutureTask<String?>? = null
    private val links = File(context.filesDir, "drawing-sync/links.json")
    private fun row() = JSONArray(links.readText()).getJSONObject(0)
    private fun operation() = row().getString("operation")
    private fun version(n: Int) = JSONObject().put("id", "v$n").put("number", n)
        .put("created", "2026-01-0${n}T00:00:00Z")
    private fun listing(n: Int) = JSONObject().put("files", JSONArray().put(
        JSONObject().put("id", id).put("name", "test.dwg")
            .put("versions", JSONArray().put(version(n + 1)).put(version(n)))
    )).toString()
    private fun head(n: Int, size: Int) = JSONObject().put("id", id).put("name", "renamed.dwg")
        .put("version", "v$n").put("size", size).put("folder", "moved").toString()

    private fun expect(path: String, body: String = "{}", code: Int = 200) {
        replies.add(Reply(path, code, body.toByteArray()))
    }

    private fun transfer(retry: Boolean = false): List<Request> {
        requests.clear()
        check(sync.synchronize(client) { false } == retry) { "Unexpected retry. ${sync.flow()}" }
        return checkRequests()
    }

    private fun checkRequests(): List<Request> {
        check(replies.isEmpty()) { "Missing requests: ${replies.map { it.route }}" }
        for (request in requests) {
            val actual = request.requestMethod + " " + request.url.file
            check(request.expected.route == actual) { "Expected ${request.expected.route}, received $actual" }
            check(request.getRequestProperty("X-OpenCadCloud-Project") == project)
            if (request.requestMethod != "GET") check(request.getRequestProperty("X-CSRF-Token") == "test")
            check(request.closed)
        }
        return requests.toList()
    }

    fun shareRetry() {
        sessions.save(snapshot(owner))
        online = true
        local.writeText("AC1027-local")
        val hash = CadTextGlyphs.sha256(local)
        val expected = DisplayedShare(DraftBinding(uri.toString(), hash, "0:0:1"), CloudSessionStore.changes.value)
        val initial = JSONObject().put("id", "test-link").put("operation", "test-op")
            .put("uri", uri.toString()).put("account", owner).put("project", project)
            .put("fileId", id).put("baseVersion", "v4").put("syncedHash", hash)
            .put("state", "synced").put("name", local.name).put("error", "")
        fun persist(value: JSONObject) = links.writeText(JSONArray().put(value).toString())
        persist(initial)
        fun share(version: Int?, code: Int = 200, link: Boolean = false): Result<String> {
            requests.clear()
            expect("GET /api/me", JSONObject().put("user", JSONObject().put("id", owner).put("name", "Sample")).toString())
            expect("GET /auth", """<meta name="csrf-token" content="test">""")
            if (version != null) expect("GET /api/file-sync/$id", head(version, local.length().toInt()), code)
            if (link) expect("POST /api/shares", """{"url":"/abcdefghijklmnopqrstuv"}""", 201)
            val result = runCatching { sync.shareLink(uri, local.name, local, expected, client) }
            check(replies.isEmpty() && requests.all { it.requestMethod + " " + it.url.file == it.expected.route })
            check(requests.count { it.url.path == "/api/shares" } == if (link) 1 else 0)
            return result
        }
        val previous = DrawingSync.activeUri
        try {
            DrawingSync.activeUri = uri.toString()
            check(share(4, 503).isFailure && row().optString("error").isNotEmpty())
            check(share(4, link = true).getOrThrow() == client.base + "/abcdefghijklmnopqrstuv")
            check(requests.last().json().getString("id") == id && row().optString("error").isEmpty())
            check(share(5).isFailure && row().getString("baseVersion") == "v4")
            persist(initial.put("pendingDownload", JSONObject().put("before", hash)))
            check(share(null).isFailure && row().has("pendingDownload"))
            check(CadTextGlyphs.sha256(local) == hash)
        } finally {
            DrawingSync.activeUri = previous
        }
    }

    fun runHandover(network: TransferNetwork) {
        check(context.getSharedPreferences("sync-network", Context.MODE_PRIVATE)
            .edit().putBoolean("wifi-only", true).commit())
        val session = snapshot(owner)
        sessions.save(session)
        client.restoreSession(session, offline = true)
        network.copyFixture(local)
        sync.enqueue(uri, "copy.dwg", destination = CloudDestination(project, "child", owner))
        try {
            wifiOnlyDrawingWithIssueAndAttachment()
        } finally {
            network.restoreWifi()
        }
    }

    fun run() {
        staleSessionRead()
        val session = snapshot(owner)
        sessions.save(session)
        client.restoreSession(session, offline = true)
        local.writeText("AC1027-local")
        sync.enqueue(uri, local.name, destination = CloudDestination(project, "child", owner))
        check(transfer(retry = true).isEmpty() && sync.flow().single().state == "pending")
        online = true
        pendingOwnership()
        conflictAndRename()
        wifiOnlyDrawingWithIssueAndAttachment()
        download()
        recoverReceipt()
        conflictDuringLogout()
        pinUnvisitedSubtree()
        privateRecoveryAfterFailedCommit()
    }

    private fun staleSessionRead() {
        sessions.save(snapshot(owner))
        val replacement = snapshot("other")
        check(sessions.load {
            CloudSessionStore(context).save(replacement)
            throw javax.crypto.AEADBadTagException()
        } == null)
        check(sessions.load() == replacement)
        val revision = CloudSessionStore.changes.value
        check(sessions.load { throw java.security.KeyStoreException("temporary") } == null)
        check(sessions.load() == replacement && CloudSessionStore.changes.value == revision)
        check(sessions.load { throw javax.crypto.AEADBadTagException() } == null)
        check(sessions.sessionRevision() == null)
        sessions.save(snapshot(owner))
        sessions.clear()
        check(sessions.load() == null)
    }

    fun recoveryIdentity() {
        sessions.save(snapshot(owner))
        local.writeText("AC1027-private")
        val hash = CadTextGlyphs.sha256(local)
        val store = sync.recoveryStore(uri)
        fun fork() = checkNotNull(DrawingSaveFallback.commitOrKeepLocal(
            local, hash, "plan.dwg", store,
        ) { throw DrawingRevisionConflict("conflict") }.local)
        val first = fork()
        val old = Uri.fromFile(first)
        sync.enqueue(old, first.name, destination = CloudDestination(project, "child", owner))
        val revision = sessions.sessionRevision()
        val generation = CloudSessionStore.changes.value
        check(sync.captureSaveLink(old, revision, generation) != null)
        val queued = operation()
        check(first.delete())
        val second = fork()
        val fresh = Uri.fromFile(second)
        check(fresh != old && !first.exists() && CadTextGlyphs.sha256(second) == hash)
        check(sync.captureSaveLink(fresh, revision, generation) == null)
        sync.enqueue(fresh, second.name, linkedOnly = true)
        check(sync.flow().size == 1 && operation() == queued && requests.isEmpty())
        sync.cancel(sync.flow().single().id)
        client.restoreSession(snapshot(owner), offline = true)
        val drawing = CloudDrawing(id, "v1", "site.dwg", local.length())
        val original = sync.bind(client, project, drawing, local)
        val phoneFile = File(checkNotNull(original.path))
        phoneFile.writeText("AC1027-phone")
        sync.enqueue(original, drawing.name, linkedOnly = true)
        online = true
        val pending = sync.flow().single { it.state == "pending" }
        val rows = JSONArray(links.readText())
        val job = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == pending.id }
        expect("GET /api/file-sync/operations/" + job.getString("operation"), code = 404)
        expect("POST /api/upload-queue", """{"error":"conflict"}""", 409)
        transfer()
        val conflict = sync.conflicts().single()
        val head = CloudDrawing(id, "v2", "site.dwg", 100, 2)
        val bad = runCatching {
            sync.resolve(client, conflict, false, head) { folder, name, snapshot ->
                stagePhoneCopy(folder, name, snapshot).also { it.file.writeText("AC1027-wrong") }
            }
        }
        check(bad.isFailure && sync.conflicts().single() == conflict)
        val previous = File(context.filesDir, "drawings/" + CadTextGlyphs.sha256(phoneFile) +
            "/site - " + ui("Telefon") + ".dwg")
        sync.resolve(client, conflict, false, head)
        val phoneCopy = store.list().single { it.file != second }.file
        check(!previous.exists() && phoneCopy.readBytes().contentEquals(phoneFile.readBytes()))
        check(sync.captureSaveLink(Uri.fromFile(phoneCopy), revision, generation) == null)
        check(sync.conflicts().isEmpty() && store().flow().any { it.state == "pull" })
        phoneFile.appendText("-changed")
        expect("GET /api/file-sync/$id", head(2, 100))
        check(transfer().size == 1)
        val changed = sync.conflicts().single()
        check(changed.operation != conflict.operation && changed.linkedFile == id)
        check(phoneCopy.readText() == "AC1027-phone")
        sync.resolve(client, changed, false, head)
        val remote = "AC1027-remote"
        requests.clear()
        expect("GET /api/file-sync/$id", head(2, remote.length))
        expect("GET /api/versions/v2/original", remote)
        expect("GET /api/versions/v2/cad")
        expect("GET /api/files?folder=moved", listing(2))
        val interrupted = DrawingSync(context, scheduleWork = {}, networkAllowed = { true },
            publish = { target, bytes, before, after ->
                MarkupCommit(context).replace(target, bytes, before, after)
                throw IOException("interrupted after publication")
            })
        check(interrupted.synchronize(client) { false })
        checkRequests()
        check(phoneFile.readText() == remote && store().flow().single { it.id == changed.id }.state == "pull")
        requests.clear()
        expect("GET /api/file-sync/$id", head(2, remote.length))
        check(!store().synchronize(client) { false })
        check(checkRequests().size == 1)
        check(phoneFile.readText() == remote && store().flow().single { it.id == changed.id }.synced)
        check(store.list().any { it.file.readText() == "AC1027-phone-changed" })
    }

    private fun privateRecoveryAfterFailedCommit() {
        sessions.save(snapshot(owner))
        val drawing = CloudDrawing("private", "v1", "private.dwg", local.length())
        val original = sync.bind(client, project, drawing, local)
        val alias = Uri.fromFile(local.copyTo(File(context.filesDir, "recent-drawings/history/private.dwg")))
        val output = File(context.filesDir, "verified.dwg").apply { writeText("AC1027-updated") }
        val hash = CadTextGlyphs.sha256(output)
        val (copy, warning) = DrawingSaveFallback.commitOrKeepLocal(
            output, hash, drawing.name, sync.recoveryStore(original),
        ) {
            // Logout may race with the provider write. The already-selected destination
            // must still be private to its original account.
            sessions.save(snapshot("other"))
            throw IOException("forced write failure")
        }
        val file = checkNotNull(copy)
        val target = Uri.fromFile(file)
        check(!warning.isNullOrBlank() && CadTextGlyphs.sha256(file) == hash)
        check(context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE).edit()
            .putString(alias.toString(), target.toString())
            .putString(original.toString(), target.toString()).commit())
        val library = DrawingLibrary(File(context.filesDir, "drawings"))
        check(file !in library.entries("root"))
        check(runCatching { library.file(library.id(file)) }.isFailure)
        val access = DocumentAccess(context)
        for (candidate in listOf(target, alias, original)) check(access.resolve(candidate) == null)
        check(store().recoveryFiles().isEmpty())
        check(runCatching { sync.recoveryStore(original) }.isFailure)
        check(runCatching { sync.recoveryStore(target) }.isFailure)
        sessions.clear()
        check(access.resolve(target) == null && store().recoveryFiles().isEmpty())
        sessions.save(snapshot(owner))
        check(store().recoveryFiles().single() == file)
        for (candidate in listOf(target, alias, original)) check(access.resolve(candidate) == target)
        sync.stopOffline(project, drawing.id, owner)
        check(sync.recoveryStore(original).list().single().file == file)
        check(sync.recoveryStore(target).list().single().file == file)
        check(sync.recoveryStore(uri).list().none { it.file == file })
    }

    private fun pendingOwnership() {
        val op = operation()
        val item = sync.flow().single()
        val other = snapshot("other")
        replies.add(Reply("GET /api/file-sync/operations/$op", 404, "{}".toByteArray(),
            onResponse = { sessions.save(other) }))
        // An account switch after the receipt lookup must stop before queue admission.
        check(transfer().size == 1)
        check(transfer().isEmpty() && sync.flow().isEmpty())
        check(sync.destination(uri) == null && sync.recordBinding(uri, includePending = true).isEmpty())
        check(runCatching { sync.retry(item.id) }.isFailure)
        check(runCatching { sync.cancel(item.id) }.isFailure)
        check(row().getString("state") == "pending" && operation() == op)
        check(File(row().getString("snapshot")).readBytes().contentEquals(local.readBytes()))
        sessions.save(snapshot(owner))
        check(sync.recordBinding(uri, includePending = true)["_queuedHash"] == CadTextGlyphs.sha256(local))
    }

    private fun conflictAndRename() {
        fun conflict(): JSONObject {
            val op = operation()
            expect("GET /api/file-sync/operations/$op", code = 404)
            expect("POST /api/upload-queue", """{"error":"conflict"}""", 409)
            val body = transfer().last().json()
            check(body.getString("operation") == op)
            check(sync.conflicts().single().linkedFile == null)
            check(sync.cached(project, id) == null && sync.files(owner, project, "child").isEmpty())
            check(sync.recordBinding(uri)["_version"].isNullOrEmpty())
            check(transfer().isEmpty()) // No implicit retry on 409.
            return body
        }
        val initial = conflict()
        check(!initial.has("fileId") && !initial.has("baseVersion"))
        val first = sync.conflicts().single()
        sync.resolve(client, first, true, CloudDrawing(id, "v3", local.name, 100, 3, folder = "child"))
        check(operation() != first.operation && store().cached(project, id) == null)
        val pinned = conflict()
        check(pinned.getString("fileId") == id && pinned.getString("baseVersion") == "v3")
        val second = sync.conflicts().single()
        check(runCatching { sync.resolve(client, first, true, null, "stale.dwg") }.isFailure)
        sync.resolve(client, second, true, null, "copy.dwg")
        check(sync.conflicts().isEmpty() && operation() != second.operation)
    }

    /** A connected non-Wi-Fi network must not start either automatic queue. */
    private fun wifiOnlyDrawingWithIssueAndAttachment() = kotlinx.coroutines.runBlocking {
        // Android uses a platform-specific URL connection for HTTPS. Check PATCH
        // support without connecting, then exercise the payload on the test double.
        val platform = URL("https://transfer.invalid").openConnection() as HttpURLConnection
        try {
            platform.requestMethod = "PATCH"
            check(platform.requestMethod == "PATCH")
        } finally {
            platform.disconnect()
        }
        val attachment = File(context.filesDir, "evidence.bin")
        attachment.writeBytes(ByteArray(131073) { it.toByte() })
        var disk: String? = null
        val storage = object : RecordStorage {
            override fun read() = disk
            override fun write(value: String) { disk = value }
            override fun copyAttachments(id: String, fields: Map<String, String>) = fields
        }
        val outbox = if (phone != null) RecordOutbox(context) else RecordOutbox(storage, networkAllowed = { online }) {
            sync.recordBinding(uri)
        }
        val issue = "e".repeat(32)
        val fields = mapOf(
            "Başlık" to "Offline pin",
            "_drawing" to uri.toString(),
            "_owner" to owner,
            "_project" to project,
            "_sourceHash" to CadTextGlyphs.sha256(local),
            "_frame" to "0:0:100",
            "_pinX" to "0.2", "_pinY" to "0.4",
            "_remoteId" to issue,
            "_assignments" to """[{"type":"user","id":"$owner"}]""",
            "Ekler" to attachment.name,
            "_attachmentUris" to Uri.fromFile(attachment).toString(),
        )
        outbox.load()
        outbox.save("Issue", fields, owner)
        if (phone != null) phone.useCellular(context)
        else online = SyncNetworkPolicy.permits(wifiOnly = true, connected = true, wifi = false)
        repeat(2) {
            phone?.requireCellular()
            check(transfer(retry = true).isEmpty())
            outbox.sync(client)
            check(requests.isEmpty() && outbox.rows.value.single().phase == "pending")
            phone?.requireCellular()
        }

        if (phone != null) phone.resume(context)
        else online = SyncNetworkPolicy.permits(wifiOnly = true, connected = true, wifi = true)
        val drawingCalls = upload()
        requests.clear()
        val issuePath = "/api/versions/v4/issues"
        val existing = """{"issues":[{"id":"$issue"}]}"""
        expect("GET /api/project-options", """{"options":{},"attachmentLimitMB":1}""")
        expect("GET /api/directory", """{"users":[],"roles":[],"companies":[]}""")
        expect("GET /api/versions/v4/cad", """{"sx":1,"sy":1,"ox":0,"oy":0,"width":100,"height":100}""")
        expect("GET $issuePath", """{"revision":1,"issues":[]}""")
        expect("PUT $issuePath")
        repeat(2) { expect("GET $issuePath", existing) }
        if (phone != null) {
            // The record is already committed. Lose Wi-Fi just as the server
            // grants permission to transmit the binary, then retry on Wi-Fi.
            expect("GET /api/project-options", """{"attachmentLimitMB":1}""")
            expect("POST /api/upload-queue", """{"id":"first"}""")
            replies.add(Reply("GET /api/upload-queue/first", 200,
                """{"status":"ready"}""".toByteArray(), onResponse = { phone.useCellular(context) }))
            outbox.sync(client)
            phone.requireCellular()
            val interrupted = outbox.rows.value.single()
            check(interrupted.remote == issue && interrupted.uploaded.isEmpty())
            val sent = checkRequests().size
            check(requests.none { it.url.path == "/api/attachments/binary" })
            repeat(2) { outbox.sync(client) }
            check(requests.size == sent)
            phone.resume(context)
            expect("GET $issuePath", existing)
        }
        expect("GET /api/project-options", """{"attachmentLimitMB":1}""")
        expect("POST /api/upload-queue", """{"id":"photo"}""")
        expect("GET /api/upload-queue/photo", """{"status":"ready"}""")
        expect("POST /api/attachments/binary", """{"id":"uploaded"}""", 201)
        expect("DELETE /api/upload-queue/photo")
        expect("PATCH $issuePath/$issue")
        expect("GET $issuePath", """{"issues":[{"id":"$issue","attachments":[{"id":"uploaded"}]}]}""")
        repeat(2) { outbox.sync(client) }
        val calls = checkRequests()
        val record = outbox.rows.value.single()
        check(record.phase == "synced" && record.remote == issue && record.fields["_version"] == "v4")
        val pin = calls.single { it.requestMethod == "PUT" }.json().getJSONArray("issues").getJSONObject(0)
        check(pin.getString("id") == issue && pin.getString("fileVersion") == "V4")
        check(pin.getDouble("x") == 0.2 && pin.getDouble("y") == 0.4)
        val tickets = calls.filter { it.expected.route == "POST /api/upload-queue" }
        check(tickets.size == if (phone == null) 1 else 2)
        for (call in tickets) {
            val ticket = call.json()
            check(ticket.getString("version") == "v4" && ticket.getString("resource") == issue)
        }
        val linked = calls.single { it.requestMethod == "PATCH" }.json().getJSONArray("appendAttachments")
        check(linked.length() == 1 && linked.getJSONObject(0).getString("id") == "uploaded")
        val upload = calls.single { it.url.path == "/api/attachments/binary" }
        check(upload.payload.toByteArray().contentEquals(attachment.readBytes()))
        check(drawingCalls.count { it.url.path == "/api/files/binary" } == 1)
        phone?.record(local.length(), upload.payload.size())
        if (phone == null) {
            verifyLostAttachmentReceipt(record, attachment, issuePath, existing)
        }
    }

    private suspend fun verifyLostAttachmentReceipt(
        saved: LocalRecord, attachment: File, issuePath: String, existing: String,
    ) {
        // Isolate a pending upload to a known issue. No create or identity changes are allowed.
        val row = saved.copy(phase = "pending", uploaded = emptyMap())
        var disk = JSONArray().put(row.json()).toString()
        fun reopen() = RecordOutbox(object : RecordStorage {
            override fun read() = disk
            override fun write(value: String) { disk = value }
            override fun copyAttachments(id: String, fields: Map<String, String>) = fields
        })
        requests.clear()
        val first = reopen()
        first.load()
        expect("GET $issuePath", existing)
        expect("GET /api/project-options", """{"attachmentLimitMB":1}""")
        expect("POST /api/upload-queue", """{"id":"lost"}""")
        expect("GET /api/upload-queue/lost", """{"status":"ready"}""")
        replies.add(Reply("POST /api/attachments/binary", 201, byteArrayOf(), onResponse = {
            check(JSONArray(disk).getJSONObject(0).getString("phase") == "sending")
            throw IOException("Simulated response loss")
        }))
        expect("DELETE /api/upload-queue/lost")
        first.sync(client)
        val sent = checkRequests().single { it.url.path == "/api/attachments/binary" }
        check(sent.payload.toByteArray().contentEquals(attachment.readBytes()))
        requests.clear()
        val restarted = reopen()
        restarted.load()
        repeat(2) { restarted.sync(client) }
        check(requests.isEmpty() && restarted.rows.value.single().phase == "uncertain")
        expect("GET $issuePath", existing)
        restarted.reconcile(client, saved.id, null, AttachmentReview(restarted.rows.value.single(), emptyList()))
        check(checkRequests().size == 1)
        val confirmed = restarted.rows.value.single()
        check(confirmed.phase == "pending" && confirmed.remote == saved.remote)
        check(confirmed.fields["_version"] == "v4")
    }

    private fun upload(): List<Request> {
        val op = operation()
        val start = DrawingSync.transferChanges.value
        expect("GET /api/file-sync/operations/$op", code = 404)
        expect("POST /api/upload-queue", """{"id":"ticket"}""")
        expect("GET /api/upload-queue/ticket", """{"status":"ready"}""")
        replies.add(Reply("POST /api/files/binary", 201,
            """{"id":"v4","fileId":"$id"}""".toByteArray(), onResponse = {
                // A second worker must yield immediately, while UI snapshots remain readable.
                val reader = FutureTask {
                    val flow = sync.flow()
                    flow.single().state == "uploading" && sync.flow() === flow &&
                        sync.synchronize(client) { false }
                }
                Thread(reader, "cloud-transfer-reader").start()
                check(reader.get(5, TimeUnit.SECONDS))
            }))
        expect("DELETE /api/upload-queue/ticket")
        expect("GET /api/files?folder=child", listing(4))
        val calls = transfer()
        val admission = calls[1].json()
        check(admission.getString("name") == "copy.dwg" && admission.getString("operation") == op)
        check(!admission.has("fileId") && !admission.has("baseVersion") && !admission.has("delta"))
        check(calls[3].getRequestProperty("X-Upload-Ticket") == "ticket")
        check(calls[3].payload.toByteArray().contentEquals(local.readBytes()))
        check(DrawingSync.transferChanges.value > start && !File(row().getString("snapshot")).exists())
        if (phone != null) return calls
        online = false
        check(transfer(retry = true).isEmpty())
        val offline = store().files(owner, project, "child").single()
        check(offline.id == id && offline.version == "v4" && offline.number == 4)
        check(offline.created == java.time.Instant.parse("2026-01-04T00:00:00Z").toEpochMilli())
        check(store().cached(project, id) == uri && sync.flow().single().synced)
        online = true
        return calls
    }

    private fun publishAndReadIndex(target: Uri, file: File, before: String, after: String) {
        check(file.length() >= 8L * 1024 * 1024)
        val waiting = CountDownLatch(1)
        val opened = FutureTask<String?> {
            waiting.countDown()
            DrawingSync.awaitPublication(target)
            store().recordBinding(target)["_version"]
        }
        reopening = opened
        Thread(opened, "cloud-reopening").start()
        check(waiting.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val reader = FutureTask {
            val current = store().flow().single()
            check(current.version?.number == 4)
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        }
        Thread(reader, "cloud-publication-reader").start()
        MarkupCommit(context).replace(target, file, before, after)
        // This times out if publication holds the shared index lock.
        val readMs = reader.get(5, TimeUnit.SECONDS)
        val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        check(!opened.isDone)
        android.util.Log.i("CloudTransferChecks", "8 MiB publication ${totalMs}ms, concurrent index read ${readMs}ms")
        // Force an optional metadata failure after the DWG itself was successfully replaced.
        CadTextGlyphs.sidecar(file).writeText("{}")
        val destination = CadTextGlyphs.sidecar(local)
        check(destination.mkdir())
        File(destination, "collision").writeText("occupied")
    }

    private fun download() {
        val header = "AC1027-new-version".toByteArray()
        val size = 8 * 1024 * 1024 + header.size
        val digest = CadTextGlyphs.sha256(local)
        expect("GET /api/file-sync/$id", head(5, size))
        expect("GET /api/versions/v5/original", "AC1027")
        transfer(retry = true)
        check(CadTextGlyphs.sha256(local) == digest && row().getString("baseVersion") == "v4")
        check(sync.flow().single().let { it.state == "synced" && it.error.isNotEmpty() })
        check(links.parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".part") })
        val zipped = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { stream ->
                stream.write(header)
                val block = ByteArray(64 * 1024)
                repeat(128) { stream.write(block) }
            }
        }
        expect("GET /api/file-sync/$id", head(5, size))
        replies.add(Reply("GET /api/versions/v5/original", 200, zipped.toByteArray(),
            mapOf("Content-Encoding" to "gzip")))
        expect("GET /api/versions/v5/cad")
        expect("GET /api/files?folder=moved", listing(5))
        val original = transfer()[1]
        check(reopening?.get(5, TimeUnit.SECONDS) == "v5")
        val sidecar = CadTextGlyphs.sidecar(local)
        check(File(sidecar, "collision").delete() && sidecar.delete())
        check(original.getRequestProperty("If-None-Match").orEmpty().contains(digest))
        check(local.length() == size.toLong() && sync.flow().single().synced)
        check(store().files(owner, project, "child").isEmpty())
        val moved = store().files(owner, project, "moved").single()
        check(moved.name == "renamed.dwg" && moved.number == 5 && moved.version == "v5")
        check(moved.created == java.time.Instant.parse("2026-01-05T00:00:00Z").toEpochMilli())
        val currentHash = CadTextGlyphs.sha256(local)
        check(currentHash != digest && moved.size == local.length())
        val binding = store().recordBinding(uri, currentHash)
        check(binding["_owner"] == owner && binding["_project"] == project)
        check(binding["_version"] == "v5" && binding["_fileVersion"] == "V5")
        check(binding["_syncedHash"] == currentHash && row().getLong("bytes") == local.length())
        val tag = "W/\"$currentHash-identity\""
        expect("GET /api/file-sync/$id", head(6, size))
        replies.add(Reply("GET /api/versions/v6/original", 304, byteArrayOf(), mapOf("ETag" to tag)))
        expect("GET /api/files?folder=moved", listing(6))
        transfer()
        check(CadTextGlyphs.sha256(local) == currentHash && sync.flow().single().version?.number == 6)
        check(store().recordBinding(uri)["_version"] == "v6")
    }

    private fun recoverReceipt() {
        local.appendText("-edited")
        sync.enqueue(uri, local.name, linkedOnly = true)
        expect("GET /api/file-sync/operations/${operation()}", version(7).put("fileId", id).toString())
        check(transfer().size == 1) // Already committed. Never resend the binary.
        check(sync.flow().single().let { it.synced && it.version?.number == 7 })
        check(row().getString("syncedHash") == CadTextGlyphs.sha256(local))
    }

    private fun conflictDuringLogout() {
        local.writeText("AC1027-phone")
        sync.enqueue(uri, local.name, linkedOnly = true)
        expect("GET /api/file-sync/operations/${operation()}", code = 404)
        expect("POST /api/upload-queue", """{"error":"conflict"}""", 409)
        transfer()
        val head = CloudDrawing(id, "v8", "renamed.dwg", 20, 8, folder = "moved")
        val conflict = sync.conflicts().single()
        val copies = LocalDrawings(File(context.filesDir, "drawings"))
        fun rejectDuringStage(interrupt: () -> Unit) {
            var interrupted = false
            val result = runCatching {
                sync.resolve(client, conflict, false, head) { folder, name, source ->
                    stagePhoneCopy(folder, name, source).also {
                        interrupt()
                        interrupted = true
                    }
                }
            }
            check(interrupted && result.isFailure && copies.list().isEmpty())
            check(links.parentFile!!.listFiles().orEmpty().none { it.name.startsWith("conflict-") })
        }
        rejectDuringStage {
            sessions.clear()
            sessions.save(snapshot(owner)) // Even the same user has a new session.
        }
        check(sync.conflicts().single() == conflict)
        rejectDuringStage {
            local.appendText("-updated")
            sync.enqueue(uri, local.name, linkedOnly = true)
        }
        val fresh = sync.conflicts().single()
        check(fresh.operation != conflict.operation)
        sync.resolve(client, fresh, false, head)
        check(copies.list().single().file.readText() == local.readText())
        check(sync.conflicts().isEmpty())
    }

    private fun pinUnvisitedSubtree() {
        val prefs = context.getSharedPreferences("cloud-navigation", Context.MODE_PRIVATE)
        check(prefs.all.isEmpty())
        val leafId = "f".repeat(32)
        val payload = "AC1027-leaf"
        val folders = JSONArray()
        for ((id, parent) in listOf("pinned" to "root", "nested" to "pinned", "leaf" to "nested",
            "unrelated" to "root")) {
            folders.put(JSONObject().put("id", id).put("parent", parent).put("name", id))
        }
        val remote = JSONObject().put("id", leafId).put("name", "leaf.dwg")
            .put("versions", JSONArray().put(version(8).put("size", payload.length)))
        val pins = FolderSync(context, sync)
        fun fetch(onDownloaded: () -> Unit) {
            requests.clear()
            expect("GET /api/folders", JSONObject().put("folders", folders).toString())
            expect("GET /api/files?folder=pinned", """{"files":[]}""")
            expect("GET /api/files?folder=nested", """{"files":[]}""")
            expect("GET /api/files?folder=leaf", JSONObject().put("files", JSONArray().put(remote)).toString())
            expect("GET /api/versions/v8/original", payload)
            replies.add(Reply("GET /api/versions/v8/cad", 200, "{}".toByteArray(), onResponse = onDownloaded))
            check(!pins.synchronize(client) { false })
            checkRequests()
        }
        pins.set(owner, project, "pinned", true)
        fetch {
            pins.set(owner, project, "pinned", false)
            pins.set(owner, project, "pinned", true)
        }
        // A previous download cannot recreate a removed pin or complete a new selection.
        check(sync.cached(project, leafId) == null)
        check(pins.state(owner, project)["pinned"] == "sync")
        fetch {}
        check(FolderSync(context).selected(owner, project) == setOf("pinned"))
        check(FolderSync(context).state(owner, project)["pinned"] == "offline")
        overlappingFolderRemoval(folders, remote, leafId)
        online = false
        val offline = GatewayClient(client.base) { throw IOException("offline") }
        offline.restoreSession(snapshot(owner), offline = true)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val browser = GatewayState(scope, context.cacheDir, prefs, sessions, context)
            val cached = browser.loadFolders(offline, project)
            val path = cloudFolderPath(cached, "leaf")
            check(path.map { it.id } == listOf("pinned", "nested", "leaf"))
            check(browser.loadDrawings(offline, project, "nested").isEmpty())
            val drawing = browser.loadDrawings(offline, project, path.last().id).single()
            check(drawing.id == leafId && drawing.version == "v8" && drawing.number == 8)
            val file = checkNotNull(store().cached(project, drawing.id))
            check(File(checkNotNull(file.path)).readText() == payload)
            check(runCatching { sync.stopOffline(project, leafId, "other") }.isFailure)
            check(sync.cached(project, leafId) == file)
            sessions.save(snapshot("other"))
            check(browser.loadFolders(offline, project).isEmpty())
            check(browser.loadDrawings(offline, project, "leaf").isEmpty())
            check(store().cached(project, leafId) == null && !store().canAccessOriginal(file))
        } finally {
            scope.cancel()
        }
    }

    private fun overlappingFolderRemoval(folders: JSONArray, remote: JSONObject, leafId: String) {
        val pins = FolderSync(context, sync)
        val listing = JSONObject().put("folders", folders).toString()
        val leaf = checkNotNull(sync.cached(project, leafId))
        pins.set(owner, project, "nested", true)
        fun add(id: String, folderOnly: Boolean) = sync.bind(
            client, project, CloudDrawing(id, "v1", "$id.dwg", local.length()), local,
            "pinned", folderOnly = folderOnly,
        )
        val explicit = add("manual", false)
        val first = add("first", true)
        val second = add("second", true)
        fun checkIntact() {
            check(FolderSync(context).selected(owner, project) == setOf("pinned", "nested"))
            check(store().cached(project, "first") == first && store().cached(project, "second") == second)
            check(store().cached(project, leafId) == leaf)
        }
        // Cancellation after the listing and a blocked last file must not partially
        // detach the first file or retire either subscription.
        requests.clear()
        var cancelled = false
        replies.add(Reply("GET /api/folders", 200, listing.toByteArray(), onResponse = { cancelled = true }))
        val stopped = runCatching { pins.apply(client, project, "pinned", false) { cancelled } }
        check(stopped.exceptionOrNull() is java.io.InterruptedIOException)
        checkIntact()
        val previous = DrawingSync.activeUri
        try {
            DrawingSync.activeUri = second.toString()
            expect("GET /api/folders", listing)
            check(runCatching { pins.apply(client, project, "pinned", false) }.isFailure)
            checkIntact()
        } finally {
            DrawingSync.activeUri = previous
        }
        checkRequests()
        // Simulate process death between the removal marker and index replacement.
        val pinIndex = File(links.parentFile, "folders.json")
        val pending = JSONArray(pinIndex.readText())
        pending.getJSONObject(0).put("removing", true)
            .put("removalParents", JSONObject().put("pinned", "root"))
        pinIndex.writeText(pending.toString())
        requests.clear()
        // The source directory disappeared while the app was stopped.
        expect("GET /api/folders", """{"folders":[]}""")
        expect("GET /api/folders", listing)
        expect("GET /api/files?folder=nested", """{"files":[]}""")
        expect("GET /api/files?folder=leaf", JSONObject().put("files", JSONArray().put(remote)).toString())
        check(!FolderSync(context, store()).synchronize(client) { false })
        checkRequests() // The nested copy needed no second download.
        check(pins.selected(owner, project) == setOf("nested"))
        check(store().cached(project, leafId) == leaf && store().cached(project, "manual") == explicit)
        check(store().cached(project, "first") == null && store().cached(project, "second") == null)
        check(store().canAccessOriginal(first) && store().canAccessOriginal(second))
        check(File(checkNotNull(first.path)).isFile && File(checkNotNull(second.path)).isFile)
    }

    private class Reply(
        val route: String, val code: Int, val bytes: ByteArray,
        val headers: Map<String, String> = emptyMap(), val onResponse: () -> Unit = {},
    )

    private class Request(url: URL, val expected: Reply) : HttpURLConnection(url) {
        override fun setRequestMethod(value: String) {
            if (value == "PATCH") method = value else super.setRequestMethod(value)
        }
        val payload = ByteArrayOutputStream()
        private val properties = mutableMapOf<String, String>()
        var closed = false
        private val status by lazy { expected.onResponse(); expected.code }
        override fun setRequestProperty(key: String, value: String) { properties[key] = value }
        override fun getRequestProperty(key: String) = properties[key]
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = expected.headers[name.orEmpty()]
        override fun getHeaderFields() = expected.headers.mapValues { listOf(it.value) }
        override fun getContentLengthLong() = expected.bytes.size.toLong()
        override fun getInputStream() = expected.bytes.inputStream().also { check(status != 304) }
        override fun getErrorStream() = expected.bytes.inputStream()
        override fun getOutputStream() = payload
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        fun json() = JSONObject(payload.toString("UTF-8"))
    }
}

/** Resolve only a complete, acyclic chain from the current authorized folder listing. */
private fun cloudFolderPath(folders: List<CloudFolder>, leaf: String?): List<CloudFolder> {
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
