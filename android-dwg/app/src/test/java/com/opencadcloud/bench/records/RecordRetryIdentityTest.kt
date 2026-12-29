package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecordRetryIdentityTest {
    private val fields = mapOf(
        "Başlık" to "Şantiye", "_owner" to "me", "_project" to "personal",
        "_assignments" to """[{"type":"user","id":"me"}]""",
        "_drawing" to "file:///a.dwg", "_frame" to "0:0:1", "_pinX" to "0.1", "_pinY" to "0.2",
    )
    private val requestId = "a".repeat(32)

    private fun local(kind: String = "Issue", remote: String = "") = LocalRecord(
        "local", kind, fields + ("_localPin" to "true"), owner = "me", remote = remote, phase = "uncertain",
    )

    // Give each reopen its own RecordState, just as after process death.
    private class Disk(seed: LocalRecord) {
        private var data = JSONArray().put(seed.json()).toString()

        suspend fun open(binding: Map<String, String> = emptyMap()): RecordOutbox {
            val storage = object : RecordStorage {
                override fun read() = data
                override fun write(value: String) { data = value }
                override fun copyAttachments(id: String, fields: Map<String, String>) = fields
            }
            return RecordOutbox(storage, resolveBinding = { binding }).also { it.load() }
        }
    }

    private class Server {
        val calls = mutableListOf<String>()
        val posts = mutableListOf<JSONObject>()
        var beforeRead: () -> Unit = {}
        var onRequest: (String, String, JSONObject?) -> String? = { _, _, _ -> null }
        var attachments = "[]"
        var tasks = """[{"id":"task1"}]"""
        var offline = false
        val client = GatewayClient("https://test.invalid") { url ->
            calls.add(url.path)
            object : HttpURLConnection(url) {
                private val body = ByteArrayOutputStream()
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    if (offline) throw IOException("Offline")
                    if (doOutput) posts.add(JSONObject(body.toString("UTF-8")))
                    val response = onRequest(url.path, requestMethod, if (doOutput) posts.last() else null) ?: when (url.path) {
                        "/api/project-options" -> """{"options":{}}"""
                        "/api/directory" -> """{"users":[],"roles":[],"companies":[]}"""
                        "/api/all-issues" -> """{"issues":[]}"""
                        "/api/standalone-issues" -> """{"item":{"id":"issue1"}}"""
                        "/api/standalone-issues/issue1" -> """{"issues":[{"id":"issue1","attachments":$attachments}]}"""
                        "/api/tasks" -> if (doOutput) """{"id":"task1"}""" else """{"tasks":$tasks}"""
                        "/api/versions/v1/cad" -> """{"sx":1,"sy":1,"ox":0,"oy":0,"width":1,"height":1}"""
                        "/api/versions/v1/issues" -> """{"issues":[{"id":"issue1"}],"revision":1}"""
                        else -> throw AssertionError("Unexpected request to ${url.path}")
                    }
                    beforeRead()
                    return response.byteInputStream()
                }
            }
        }

        init { login("me") }

        fun login(owner: String) {
            val session = JSONObject("""{"base":"https://test.invalid","csrf":"stub","cookies":[]}""")
                .put("account", owner).put("expires", System.currentTimeMillis() + 60000)
            client.restoreSession(session.toString(), offline = true)
        }
    }

    @Test fun pinnedTaskAndIssueSurviveSaveSyncAndListReopen() = runBlocking {
        val server = Server()
        val taskList = JSONArray()
        var issues = JSONArray()
        val mapping = JSONObject("""{"sx":1,"sy":1,"ox":0,"oy":0,"width":1,"height":1}""")
        server.onRequest = { path, verb, body ->
            when (path) {
                "/api/tasks" -> if (body == null) JSONObject().put("tasks", taskList).toString() else {
                    assertEquals("POST", verb)
                    assertEquals("v1", body.getJSONObject("pin").getString("versionId"))
                    taskList.put(body.put("id", "task1").put("drawingName", "test.dwg"))
                    """{"id":"task1"}"""
                }
                "/api/all-issues" -> {
                    val items = JSONArray(issues.toString())
                    items.getJSONObject(0).put("versionId", "v1").put("drawingName", "test.dwg")
                    JSONObject().put("issues", items).toString()
                }
                "/api/versions/v1/issues" -> {
                    if (body != null) {
                        assertEquals("PUT", verb)
                        assertEquals(3, body.getInt("revision"))
                        issues = body.getJSONArray("issues")
                    }
                    JSONObject().put("issues", issues).put("revision", 3 + issues.length()).toString()
                }
                else -> null
            }
        }
        val disk = Disk(local("Not"))
        val outbox = disk.open()
        val binding = DraftBinding("file:///test.dwg", "revision1", "0:0:1")
        val link = mapOf("_project" to "personal", "_owner" to "me", "_version" to "v1",
            "_fileVersion" to "V1", "_syncedHash" to binding.revision)
        val ids = listOf("Görev", "Issue").associateWith { kind ->
            val draft = mutableMapOf("Başlık" to "Kontrol $kind", "Açıklama" to "Ölçü")
            val pin = PinPlacement(MeasurePoint(.25, .5), DrawingTransform(800, 400, 1f))
            assertTrue(pin.bindDraft(draft, binding, "test.dwg", link, "me", "Test"))
            outbox.save(kind, draft, "me")
        }
        disk.open().sync(server.client)
        val reopened = disk.open()
        val local = reopened.rows.value.filter { it.kind in ids }
        assertEquals(2, local.size)
        local.forEach { assertEquals(it.error, "synced", it.phase) }
        for ((kind, id) in ids) {
            val remote = server.client.listRecords(kind, "personal")
            val row = remote.single()
            assertEquals("test.dwg", row.fields["_drawingName"])
            val marker = server.client.listRecords(kind, "personal", "v1").single()
            assertEquals(row.remote, marker.remote)
            assertEquals(worldPin(row.fields, mapping), worldPin(marker.fields, mapping))
            assertEquals("Kontrol $kind", row.fields["Başlık"])
            assertEquals("Ölçü", row.fields["Açıklama"])
            assertEquals("v1", row.fields["_version"])
            assertEquals(MeasurePoint(.25, .5), worldPin(row.fields, mapping))
            assertNotNull(recordCamera(row.fields))
            val merged = RecordWorkflow.merge(local.filter { it.kind == kind }, remote, true).single()
            assertEquals(id, merged.id)
            assertEquals(binding.uri, merged.fields["_drawing"])
            assertEquals(row.remote, server.client.readRecord(kind, "personal", row.remote, "v1").getString("id"))
        }
        assertEquals(2, server.posts.size)
    }

    @Test fun interruptedStandaloneCreatesRequireARequestIdOrExplicitRecovery() = runBlocking {
        for (kind in listOf("Issue", "Görev")) {
            val server = Server()
            val row = local(kind)
            val disk = Disk(row.copy(fields = row.fields + ("_remoteId" to "issue1"), phase = "sending"))
            val reopened = disk.open()
            reopened.sync(server.client)
            assertTrue(server.calls.isEmpty())
            assertEquals("uncertain", reopened.rows.value.single().phase)

            reopened.reconcile(server.client, row.id, null)
            val key = reopened.rows.value.single().fields.getValue("_requestId")
            assertTrue(key.matches(Regex("[a-f0-9]{32}")))
            val recovered = disk.open()
            server.login("other")
            recovered.sync(server.client)
            assertTrue(server.posts.isEmpty())
            server.login("me")
            repeat(2) { recovered.sync(server.client) }
            assertEquals(key, server.posts.single().getString("requestId"))
            assertEquals("synced", disk.open().rows.value.single().phase)
        }
    }

    @Test fun recoveryOffersOnlyCandidatesForThePendingDrawingVersion() {
        val server = Server()
        val issue = local().copy(fields = fields + ("_version" to "v1"))
        val candidate = issue.recoveryCandidates(server.client).single()
        assertEquals("issue1", candidate.remote)
        assertEquals("v1", candidate.fields["_version"])
        assertEquals(listOf("/api/versions/v1/issues"), server.calls)
        server.tasks = """[{"id":"other","pin":{"versionId":"v2"}},{"id":"same","pin":{"versionId":"v1"}},{"id":"plain"}]"""
        val task = issue.copy(kind = "Görev")
        assertEquals(listOf("same"), task.recoveryCandidates(server.client).map { it.remote })
        assertEquals(3, local("Görev").recoveryCandidates(server.client).size)
        assertTrue(local().recoveryCandidates(server.client).isEmpty())
        assertEquals("/api/all-issues", server.calls.last())
        assertTrue(server.posts.isEmpty())
    }

    @Test fun versionedIssuesNeedTheIssueIdAndKeepTheOriginalVersion() = runBlocking {
        val server = Server()
        val versioned = local().copy(fields = fields + mapOf("_version" to "v1", "_requestId" to requestId))
        val unknown = Disk(versioned).open()
        unknown.sync(server.client)
        assertTrue(server.calls.isEmpty())
        unknown.reconcile(server.client, versioned.id, null)
        assertTrue(unknown.rows.value.single().fields.getValue("_remoteId").isNotBlank())

        val known = versioned.copy(fields = fields + mapOf("_version" to "v1", "_remoteId" to "issue1"))
        val newer = mapOf("_owner" to "me", "_project" to "personal", "_version" to "v2")
        val reopened = Disk(known).open(newer)
        reopened.sync(server.client)
        val receipt = reopened.rows.value.single()
        assertEquals("synced", receipt.phase)
        assertEquals("v1", receipt.fields["_version"])
        assertEquals("issue1", receipt.remote)
        assertTrue(server.posts.isEmpty())
    }

    @Test fun failedPreflightCannotEraseAnUnconfirmedCreateOrReplaceItsKey() = runBlocking {
        val server = Server()
        val task = local("Görev")
        val disk = Disk(task.copy(fields = task.fields + ("_requestId" to requestId)))
        server.offline = true
        disk.open().sync(server.client)
        val reopened = disk.open()
        assertEquals("uncertain", reopened.rows.value.single().phase)
        server.offline = false
        reopened.reconcile(server.client, task.id, null)
        reopened.sync(server.client)
        assertEquals(requestId, server.posts.single().getString("requestId"))
    }

    @Test fun changedAttachmentsRequireAnotherReviewBeforeRetry() = runBlocking {
        val server = Server()
        val row = local(remote = "issue1")
        val disk = Disk(row)
        val outbox = disk.open()
        val reviewed = AttachmentReview(row, emptyList())
        server.attachments = """[{"id":"new","name":"plan.pdf","size":42}]"""
        assertTrue(runCatching { outbox.reconcile(server.client, row.id, null) }.isFailure)
        assertTrue(runCatching {
            outbox.reconcile(server.client, row.id, null, reviewed)
        }.exceptionOrNull() is ReviewChanged)
        val fresh = AttachmentReview.capture(row, server.client.readRecord(row.kind, row.project, row.remote))
        assertTrue(runCatching {
            outbox.reconcile(server.client, row.id, null, fresh.copy(row = row.copy(number = "99")))
        }.exceptionOrNull() is ReviewChanged)
        assertEquals(row, disk.open().rows.value.single())
        assertTrue(server.posts.isEmpty())
        outbox.reconcile(server.client, row.id, null, fresh)
        assertEquals(row.copy(phase = "pending"), disk.open().rows.value.single())
    }

    @Test fun matchingCannotRetargetAKnownReceiptOrCrossAnAccountBoundary() = runBlocking {
        val server = Server()
        val row = local(remote = "issue1")
        val disk = Disk(row)
        val outbox = disk.open()
        val same = row.copy(id = "server", phase = "synced")
        for (other in listOf(
            same.copy(owner = "other"), same.copy(remote = "issue2"),
            same.copy(fields = same.fields + ("_version" to "v1")),
        )) {
            val failure = runCatching { outbox.reconcile(server.client, row.id, other, AttachmentReview(row, emptyList())) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
        assertTrue(server.calls.isEmpty())
        assertEquals(row, disk.open().rows.value.single())
        outbox.reconcile(server.client, row.id, same, AttachmentReview(row, emptyList()))
        assertEquals(row.copy(phase = "pending"), disk.open().rows.value.single())
    }

    @Test fun aSessionSwitchDuringLookupKeepsTheOriginalUncertainRow() = runBlocking {
        val server = Server()
        val row = local()
        val disk = Disk(row)
        val outbox = disk.open()
        val candidate = row.copy(id = "server", remote = "issue1", phase = "synced")
        server.beforeRead = { server.login("other") }
        val failure = runCatching { outbox.reconcile(server.client, row.id, candidate) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(row, disk.open().rows.value.single())
        server.login("me")
        server.beforeRead = {}
        outbox.reconcile(server.client, row.id, candidate)
        assertEquals("issue1", disk.open().rows.value.single().remote)
    }
}
