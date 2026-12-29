package com.opencadcloud.bench

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalNoteTest {
    @get:Rule val temporary = TemporaryFolder()

    private val fields = mapOf(
        "Başlık" to "Şantiye ölçüleri",
        "Not metni" to "İç kapı genişliği 90 cm.\n\n  Çıkış yönü sağa.\nÖlçüyü Gülşah doğrulayacak.",
        "Renk" to "turquoise",
    )

    // A new storage identity makes RecordOutbox reload the serialized records.
    private class Storage(private val file: File) : RecordStorage {
        override fun read() = file.takeIf { it.isFile }?.readText()
        override fun write(value: String) = file.writeText(value)
        override fun copyAttachments(id: String, fields: Map<String, String>) = fields
    }

    private suspend fun open(): RecordOutbox {
        val outbox = RecordOutbox(Storage(File(temporary.root, "records.json")))
        outbox.load()
        return outbox
    }

    @Test fun multilineNoteAndColorSurviveReopeningAndEditingTheSameId() = runBlocking {
        assertTrue(RecordWorkflow.canSave("Not", fields, ""))
        assertFalse(RecordWorkflow.canSave("Not", fields + ("Başlık" to "   "), ""))
        val id = open().save("Not", fields, "")
        val reopened = open()
        val saved = reopened.rows.value.single()
        assertEquals(id, saved.id)
        assertEquals("Not", saved.kind)
        assertEquals("", saved.owner)
        assertEquals("Not kaydedildi", saved.status)
        fields.forEach { (key, value) -> assertEquals(value, saved.fields[key]) }

        val changes = fields + mapOf("Not metni" to "Ölçü doğrulandı.\nKapı yönü değişti.", "Renk" to "purple")
        assertEquals(id, reopened.save("Not", changes, "", existing = id))
        val edited = open().rows.value.single()
        assertEquals(id, edited.id)
        assertEquals("Not kaydedildi", edited.status)
        changes.forEach { (key, value) -> assertEquals(value, edited.fields[key]) }
    }

    @Test fun anotherAccountCannotReplaceTheSavedNote() = runBlocking {
        val id = open().save("Not", fields, "owner")
        val reopened = open()
        val original = reopened.rows.value.single()
        assertEquals("owner", original.owner)
        for (other in listOf("other", "")) {
            val rejected = runCatching {
                reopened.save("Not", fields + ("Başlık" to "Başka hesap"), other, existing = id)
            }.exceptionOrNull()
            assertTrue(rejected is IllegalArgumentException)
            assertEquals(original, reopened.rows.value.single())
        }
        assertEquals(original, open().rows.value.single())
    }

    @Test fun syncSkipsLocalNotesEvenWithAnActiveOwnerAndProject() = runBlocking {
        var requests = 0
        val client = GatewayClient("https://test.invalid") {
            requests++
            error("A local note must not reach the network")
        }
        val session = JSONObject("""{"account":"owner","base":"https://test.invalid","csrf":"stub","cookies":[]}""")
            .put("expires", System.currentTimeMillis() + 60000)
        client.restoreSession(session.toString(), offline = true)
        assertEquals("owner", client.accountId)
        // A project and assignee make this eligible for the normal issue/task sender.
        val assigned = fields + mapOf("_project" to "personal", "_assignments" to """[{"type":"user","id":"owner"}]""")
        open().save("Not", assigned, "owner")
        val reopened = open()
        val saved = reopened.rows.value.single()
        reopened.sync(client)
        assertEquals(0, requests)
        assertTrue(saved.remote.isEmpty())
        assertEquals(saved, reopened.rows.value.single())
        assertEquals(saved, open().rows.value.single())
    }
}
