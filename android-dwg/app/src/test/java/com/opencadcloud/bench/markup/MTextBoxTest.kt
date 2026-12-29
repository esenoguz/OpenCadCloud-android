package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class MTextBoxTest {
    @Test fun multilineBoxSurvivesDraftRecoveryAndUsesDrawingCoordinates() {
        val corners = listOf(MeasurePoint(1.0, 2.0), MeasurePoint(5.0, 10.0))
        val text = "Ölçüm alanı\nİkinci satır"
        val box = DraftCommand(DraftTool.MTEXT, corners, text = text)
        val restored = requireNotNull(DraftSession.command(DraftSession.command(box)))
        assertEquals(box, restored)
        val draft = MarkupDraft(corners.first(), corners.last(), text, box.color, mtext = true)
        val recovered = DraftSession.markup(DraftSession.markup(draft))
        assertEquals(draft, recovered)
        val writes = recovered.drawingWrites(10.0, 20.0, 2.0)
        assertEquals(restored.payload(10.0, 20.0, 2.0), writes.first().note)
        assertTrue(writes.last().note.startsWith("1 1 "))
        assertTrue(writes.last().note.endsWith(" 4 12.0 24.0 20.0 24.0 20.0 40.0 12.0 40.0\nTEXT_FRAME"))
        assertFalse(DraftSession.markup(DraftSession.markup(draft.copy(mtext = false))).mtext)
        assertEquals("6 0 4.0 2 12.0 24.0 20.0 40.0\n$text", restored.payload(10.0, 20.0, 2.0))
        assertFalse(box.copy(text = " ").valid())
        assertFalse(box.copy(points = corners.take(1)).valid())
        assertFalse(box.copy(points = listOf(corners.first(), MeasurePoint(1.0, 8.0))).valid())
    }
}
