package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalTrackingTest {
    @Test fun ramPinUsesOnlyTheDisplayedSourceOrItsConfirmedLibraryCopy() {
        val source = DraftBinding("content://provider/site", "hash", "0:0:1")
        val copy = source.copy(uri = "file:///drawings/site.dwg")
        val link = mapOf("_project" to "p", "_owner" to "me", "_version" to "v2", "_syncedHash" to "hash")
        fun resolve(saved: DraftBinding? = copy, origin: Map<String, String> = emptyMap(),
                    target: Map<String, String> = link) =
            RecordWorkflow.ramPin(source, saved, "me") { uri ->
                when (uri) {
                    source.uri -> origin
                    copy.uri -> target
                    else -> error("Unrelated drawing")
                }
            }
        assertEquals(source to link, resolve(origin = link))
        assertNull(resolve(null))
        assertNull(resolve(copy.copy(frame = "1:0:1")))
        assertNull(resolve(copy.copy(revision = "other")))
        assertNull(resolve(origin = link + ("_syncedHash" to "previous")))
        assertNull(resolve(target = link + ("_owner" to "other")))
        assertNull(resolve(target = link + mapOf("_queuedHash" to "hash", "_version" to "")))
        val (binding, confirmed) = requireNotNull(resolve())
        val draft = mutableMapOf("Başlık" to "Task")
        val point = PinPlacement(MeasurePoint(3.0, 7.0), DrawingTransform(800, 600))
        assertTrue(point.bindDraft(draft, binding, "site.dwg", confirmed, "me", "User"))
        assertEquals(copy.uri, draft["_drawing"])
        assertEquals("v2", draft["_version"])
        assertEquals("hash", draft["_sourceHash"])
    }

    @Test fun offlineSessionsKeepConnectionStatusOutOfAssigneeNames() {
        val client = GatewayClient("https://test.invalid")
        val data = JSONObject("""{"account":"me","base":"https://test.invalid","csrf":"stub","cookies":[]}""")
            .put("expires", System.currentTimeMillis() + 60000)
        assertEquals("Hesabım", client.restoreSession(data.toString(), offline = true))
        data.put("displayName", "Test User")
        client.restoreSession(data.toString(), offline = true)
        val restored = GatewayClient("https://test.invalid")
        assertEquals("Test User", restored.restoreSession(client.sessionSnapshot(), offline = true))
        assertEquals("me", restored.accountId)
    }

    private fun pin() = mutableMapOf("Başlık" to "Test", "_owner" to "me", "_drawing" to "file:///a.dwg",
        "_sourceHash" to "h", "_pinX" to "0.1", "_pinY" to "0.2")

    @Test fun pinDraftChangesOnlyAfterTheSelectedRevisionIsBound() {
        val draft = pin().apply {
            put("_project", "previous")
            put("_assignments", "old-team")
            put("Atananlar", "Old team")
            put("Konum", "Former project")
        }
        val saved = draft.toMap()
        val binding = DraftBinding("file:///next.dwg", "new", "0:0:1")
        val point = PinPlacement(MeasurePoint(12.0, 34.0), DrawingTransform(800, 600))
        fun bind(link: Map<String, String>) = point.bindDraft(draft, binding, "next.dwg", link, "me", "User")
        val link = mapOf("_project" to "next", "_owner" to "me", "_queuedHash" to "new")
        assertFalse(bind(emptyMap()))
        assertFalse(bind(link + ("_queuedHash" to "old")))
        assertFalse(bind(link + ("_owner" to "other")))
        assertEquals(saved, draft)
        assertTrue(bind(link))
        assertEquals("next", draft["_project"])
        assertEquals(binding.uri, draft["_drawing"])
        assertEquals("new", draft["_sourceHash"])
        assertEquals("12.0", draft["_pinX"])
        assertEquals("34.0", draft["_pinY"])
        assertEquals("Test", draft["Başlık"])
        assertFalse(listOf("_assignments", "Atananlar", "Konum", "_queuedHash").any { it in draft })
        val id = requireNotNull(draft["_remoteId"])
        draft["Konum"] = "Site"
        assertTrue(bind(link))
        assertEquals("Site", draft["Konum"])
        assertEquals(id, draft["_remoteId"])
    }

    @Test fun attachmentLimitFollowsEachSpace() {
        val personal = RecordChoices("personal", emptyMap(), emptyList(), 10)
        assertTrue(personal.acceptsAttachments(5))
        assertTrue(personal.acceptsAttachments(10))
        assertFalse(personal.acceptsAttachments(11))
        assertFalse(personal.copy(project = "project", attachmentCount = 3).acceptsAttachments(5))
    }

    @Test fun cloudPinCannotFallBackToStandaloneWhenEdited() {
        val fields = pin()
        val link = mapOf("_project" to "personal", "_owner" to "me", "_version" to "v1", "_syncedHash" to "h")
        RecordWorkflow.bindPin(fields, link, "me", "Test")
        assertTrue(RecordWorkflow.canSend("Issue", fields, "me"))
        assertEquals("v1", fields["_version"])
        RecordWorkflow.bindPin(fields, link + ("_syncedHash" to "other"), "me", "Test")
        assertFalse(RecordWorkflow.canSend("Issue", fields, "me"))
        RecordWorkflow.bindPin(fields, link + ("_project" to "shared"), "me", "Test")
        assertEquals("shared", fields["_project"])
        assertFalse(fields.containsKey("_assignments"))
        assertFalse(RecordWorkflow.canSend("Issue", fields, "another"))
    }

    @Test fun queuedAttachmentWaitsForOriginalSessionAndWifi() = attachmentTransfer(false)

    @Test fun lostBinaryReceiptWaitsForExplicitRetryAfterRestart() = attachmentTransfer(true)

    private fun attachmentTransfer(loseReceipt: Boolean) = runBlocking {
        val file = java.io.File.createTempFile("record-test", ".bin")
        val payload = ByteArray(131073) { it.toByte() }
        file.writeBytes(payload)
        try {
            var data: String? = null
            class Storage : RecordStorage {
                override fun read() = data
                override fun write(value: String) { data = value }
                override fun copyAttachments(id: String, fields: Map<String, String>) = fields
                override fun attachment(uri: String) = file
            }
            var wifi = false
            var current = true
            var creates = 0
            var tickets = 0
            var links = 0
            val binary = ByteArrayOutputStream()
            val client = GatewayClient("https://test.invalid") { url ->
                check(wifi && current)
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun setRequestMethod(value: String) { method = value }
                    override fun getOutputStream() =
                        if (url.path == "/api/attachments/binary") binary else ByteArrayOutputStream()
                    override fun getResponseCode() = 200
                    override fun getInputStream() = when (url.path) {
                        "/api/project-options" -> """{"options":{},"attachmentLimitMB":1}"""
                        "/api/directory" -> """{"users":[],"roles":[],"companies":[]}"""
                        "/api/standalone-issues" -> {
                            creates++
                            current = false // Old account receives its receipt after logout.
                            """{"item":{"id":"issue1"}}"""
                        }
                        "/api/standalone-issues/issue1" -> {
                            if (method == "PATCH") links++
                            val ids = if (links == 0) "[]" else """[{"id":"photo"}]"""
                            """{"issues":[{"id":"issue1","attachments":$ids}]}"""
                        }
                        "/api/upload-queue" -> {
                            tickets++
                            """{"id":"ticket"}"""
                        }
                        "/api/upload-queue/ticket" -> {
                            if (tickets == 1) wifi = false
                            """{"status":"ready"}"""
                        }
                        "/api/attachments/binary" -> {
                            if (loseReceipt && tickets == 2) {
                                assertTrue(data!!.contains("\"sending\""))
                                throw java.io.IOException("Lost upload receipt")
                            }
                            """{"id":"photo"}"""
                        }
                        else -> error(url.path)
                    }.byteInputStream()
                }
            }
            fun login(account: String) {
                val session = JSONObject("""{"base":"https://test.invalid","csrf":"stub","cookies":[]}""")
                    .put("account", account).put("expires", System.currentTimeMillis() + 60000)
                client.restoreSession(session.toString(), offline = true)
            }
            login("me")
            var outbox = RecordOutbox(Storage(), networkAllowed = { wifi })
            outbox.load()
            val fields = pin()
            RecordWorkflow.bindPin(fields, emptyMap(), "me", "Test")
            fields["_attachmentUris"] = "local-file"
            fields["Ekler"] = "test.bin"
            outbox.save("Issue", fields, "me")
            outbox.sync(client)
            assertEquals(0, creates)
            wifi = true
            outbox.sync(client) { current }
            assertEquals("issue1", outbox.rows.value.single().remote)
            login("other")
            outbox.sync(client)
            assertEquals(0, tickets)
            login("me")
            current = true
            outbox.sync(client)
            assertEquals(1, tickets)
            assertEquals(0, binary.size())
            wifi = true
            repeat(2) { outbox.sync(client) }
            assertArrayEquals(payload, binary.toByteArray())
            if (loseReceipt) {
                assertEquals(0, links)
                val uncertain = outbox.rows.value.single()
                assertEquals("uncertain", uncertain.phase)
                outbox = RecordOutbox(Storage(), networkAllowed = { wifi })
                outbox.load()
                login("other")
                outbox.sync(client)
                login("me")
                repeat(2) { outbox.sync(client) }
                assertEquals(2, tickets)
                assertEquals(uncertain, outbox.rows.value.single())
                assertArrayEquals(payload, binary.toByteArray())
                // The owner confirmed a retry for the existing issue.
                outbox.reconcile(client, uncertain.id, null, AttachmentReview(uncertain, emptyList()))
                repeat(2) { outbox.sync(client) }
                assertEquals(3, tickets)
                assertArrayEquals(payload + payload, binary.toByteArray())
            }
            assertEquals(1, links)
            assertEquals(1, creates)
            assertEquals("synced", outbox.rows.value.single().phase)
        } finally {
            file.delete()
        }
    }

    @Test fun personalIssuesAndTasksUsePrivateRoutesAndKeepLocalPins() = runBlocking {
        var disk: String? = null
        class Storage : RecordStorage {
            override fun read(): String? = disk
            override fun write(value: String) { disk = value }
            override fun copyAttachments(id: String, fields: Map<String, String>) = fields
        }
        val storage = Storage()
        var wifi = false
        val outbox = RecordOutbox(storage, networkAllowed = { wifi })
        val calls = mutableListOf<String>()
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                val body = ByteArrayOutputStream()
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    assertEquals("personal", getRequestProperty("X-OpenCadCloud-Project"))
                    if (doOutput) {
                        calls.add(url.path)
                        if (url.path == "/api/standalone-issues") {
                            // A new screen saves a task before the old screen receives its reply.
                            runBlocking {
                                val second = RecordOutbox(storage)
                                second.load()
                                val fields = pin()
                                RecordWorkflow.bindPin(fields, emptyMap(), "me", "Test")
                                second.save("Görev", fields, "me")
                            }
                        }
                        val data = JSONObject(body.toString())
                        assertEquals("me", data.getJSONArray("assignments").getJSONObject(0).getString("id"))
                        assertFalse(body.toString().contains("a.dwg"))
                    }
                    return when (url.path) {
                        "/api/project-options" -> """{"options":{}}"""
                        "/api/directory" -> """{"users":[{"id":"me","name":"Test"}],"roles":[],"companies":[]}"""
                        "/api/standalone-issues" -> """{"item":{"id":"issue1"}}"""
                        "/api/standalone-issues/issue1" -> """{"issues":[{"id":"issue1"}]}"""
                        "/api/tasks" -> if (doOutput) """{"id":"task1"}""" else """{"tasks":[{"id":"task1"}]}"""
                        else -> error(url.path)
                    }.byteInputStream()
                }
            }
        }
        client.restoreSession(JSONObject("""{"account":"me","base":"https://test.invalid","csrf":"stub","cookies":[]}""")
            .put("expires", System.currentTimeMillis() + 60000).toString(), offline = true)
        outbox.load()
        // Simulate an old pending device issue with an empty project.
        outbox.save("Issue", pin() + ("_project" to ""), "me", null)
        outbox.sync(client)
        assertTrue(calls.isEmpty())
        wifi = true
        outbox.sync(client)
        val reopened = RecordOutbox(Storage())
        reopened.load()
        assertEquals(setOf("Görev", "Issue"), reopened.rows.value.map { it.kind }.toSet())
        outbox.sync(client)
        assertEquals(listOf("/api/standalone-issues", "/api/tasks").sorted(), calls.sorted())
        assertTrue(outbox.rows.value.all { it.phase == "synced" && it.project == "personal" })
        val server = client.listRecords("Görev", "personal")
        assertEquals("0.1", RecordWorkflow.merge(outbox.rows.value, server, true).single().fields["_pinX"])
    }
}
