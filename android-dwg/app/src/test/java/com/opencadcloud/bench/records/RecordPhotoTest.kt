package com.opencadcloud.bench

import androidx.compose.ui.geometry.Offset
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecordPhotoTest {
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
