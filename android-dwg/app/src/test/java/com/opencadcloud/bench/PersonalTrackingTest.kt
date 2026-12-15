package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalTrackingTest {
    private fun pin() = mutableMapOf("Başlık" to "Test", "_owner" to "me", "_drawing" to "file:///a.dwg",
        "_sourceHash" to "h", "_pinX" to "0.1", "_pinY" to "0.2")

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

    @Test fun personalIssuesAndTasksUsePrivateRoutesAndKeepLocalPins() = runBlocking {
        val storage = object : RecordStorage {
            override fun read(): String? = null
            override fun write(value: String) {}
            override fun copyAttachments(id: String, fields: Map<String, String>) = fields
        }
        val outbox = RecordOutbox(storage)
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
        val fields = pin()
        RecordWorkflow.bindPin(fields, emptyMap(), "me", "Test")
        outbox.save("Görev", fields, "me", null)
        outbox.sync(client)
        outbox.sync(client)
        assertEquals(listOf("/api/standalone-issues", "/api/tasks").sorted(), calls.sorted())
        assertTrue(outbox.rows.value.all { it.phase == "synced" && it.project == "personal" })
        val server = client.listRecords("Görev", "personal")
        assertEquals("0.1", RecordWorkflow.merge(outbox.rows.value, server, true).single().fields["_pinX"])
    }
}
