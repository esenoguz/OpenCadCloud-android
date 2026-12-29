package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecordPhotoTest {
    @Test
    fun pickerBindsToOneRecordAndOnlyReadsAcceptedFiles() {
        val target = RecordAttachmentTarget("account", "drawing", "r1", "Issue", "a", null, "project")
        assertNotEquals(target, target.copy(editingId = "b"))
        assertNotEquals(target, target.copy(editingId = null))
        assertNotEquals(target, target.copy(revision = "r2"))
        val draft = mutableMapOf<String, String>()
        assertTrue(draft.appendRecordFile("content://1", 2) { "floor\nplan" })
        assertTrue(draft.appendRecordFile("content://1", 2) { error("duplicate") })
        assertTrue(draft.appendRecordFile("content://2", 2) { "photo.jpg" })
        assertFalse(draft.appendRecordFile("content://3", 2) { error("over limit") })
        assertEquals("floor plan\nphoto.jpg", draft["Ekler"])
        assertEquals("content://1\ncontent://2", draft["_attachmentUris"])
    }

    @Test
    fun shortenOnlyGeneratedCameraNames() {
        assertEquals("Foto · 123456", attachmentTitle("Foto-987654321123456.jpg"))
        assertEquals("Foto-123.jpg", attachmentTitle("Foto-123.jpg"))
        assertEquals("site-plan.jpg", attachmentTitle("site-plan.jpg"))
    }

    @Test
    fun onlyMatchingDocumentReceiptsReplaceLocalRows() {
        val items = org.json.JSONArray()
            .put(JSONObject().put("id", "a").put("name", "plan.txt"))
            .put(JSONObject().put("id", "b").put("name", "plan.txt"))
            .put(JSONObject().put("id", "c").put("name", "camera.jpg"))
        val receipts = mapOf(
            "file:///one" to JSONObject().put("id", "b").toString(),
            "file:///photo" to JSONObject().put("id", "c").toString(),
            "file:///other" to JSONObject().put("id", "missing").toString(),
            "file:///broken" to "invalid",
        )
        assertEquals(mapOf("file:///one" to "b"), linkedDocuments(items, receipts))
        assertTrue(linkedDocuments(null, receipts).isEmpty())
        assertTrue(linkedDocuments(items, emptyMap()).isEmpty())
    }

    @Test
    fun synchronizedSelectionSurvivesOpeningDetails() {
        for (kind in listOf("Görev", "Issue")) {
            val fields =
                mapOf(
                    "_project" to "personal",
                    "_version" to "v",
                    "_attachmentUris" to "file:///photo",
                    "Ekler" to "shot.jpg",
                    "Başlık" to "old",
                )
            val local = LocalRecord("local", kind, fields, "user", "r", "1", "synced")
            val remote =
                local.copy(
                    id = "remote:personal:r",
                    fields = mapOf("_project" to "personal", "Başlık" to "new"),
                )
            val list = RecordWorkflow.merge(listOf(local), listOf(remote), true).single()
            val detail = RecordWorkflow.merge(listOf(local), listOf(remote), false).single()
            assertEquals(list.id, detail.id)
            assertEquals("new", list.fields["Başlık"])
            assertEquals("shot.jpg", list.fields["Ekler"])
            assertEquals("file:///photo", list.fields["_attachmentUris"])
            val other =
                RecordWorkflow.merge(listOf(local), listOf(remote.copy(owner = "other")), true)
                    .single()
            assertFalse(other.fields.containsKey("_attachmentUris"))
            assertTrue(RecordWorkflow.merge(listOf(local), emptyList(), true).isEmpty())
        }
    }

    @Test
    fun photoTypeUsesMimeOrName() {
        assertTrue(isPhotoAttachment(JSONObject().put("name", "A.JPEG")))
        assertTrue(isPhotoAttachment(JSONObject().put("mime", "image/jpeg")))
        assertFalse(isPhotoAttachment(JSONObject().put("name", "A.dwg")))
    }

    @Test
    fun reverseDragClampsToPhotoAndRejectsEmptyCrops() {
        assertEquals(
            listOf(0, 20, 100, 60),
            cropPixels(100, 80, Offset(120f, 100f), Offset(-1f, 20f)),
        )
        assertNull(cropPixels(100, 80, Offset.Zero, Offset(1f, 50f)))
    }
}
