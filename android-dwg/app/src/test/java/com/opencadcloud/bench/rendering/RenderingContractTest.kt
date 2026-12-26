package com.opencadcloud.bench

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test

class RenderingContractTest {
    @Test fun savedTextHasItsOwnTypeAndEditableBounds() {
        val rows = readMarkupCatalog(
            """[{"handle":"31","rect":[3,6,20,8],"note":"{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;Ölçü\\P2}","mtext":true},
                {"handle":"34","rect":[1,2,3,4],"note":"Cloud"}]""",
            1.0, 2.0, 2.0,
        )
        val text = rows.single(MarkupEntry::mtext)
        assertEquals("Ölçü\n2", text.note)
        assertEquals(MeasurePoint(1.0, 2.0) to MeasurePoint(11.0, 6.0), text.bounds)
        assertEquals("Cloud", rows.single { !it.mtext }.note)
    }

    @Test fun allTypefaceStyles() {
        assertEquals(0, typefaceStyle(false, false))
        assertEquals(1, typefaceStyle(true, false))
        assertEquals(2, typefaceStyle(false, true))
        assertEquals(3, typefaceStyle(true, true))
    }

    @Test fun catalogOnlyReusesTheSameRevisionAndFrame() {
        val cache = MarkupCatalog()
        val binding = DraftBinding("file", "v1", "frame")
        val rows = readMarkupCatalog(
            """[{"handle":"A","rect":[14,22,8,10],"note":"A","color":230}]""",
            10.0, 20.0, 2.0,
        )
        assertEquals(MeasurePoint(2.0, 1.0) to MeasurePoint(6.0, 6.0), rows.single().bounds)
        cache.remember(binding, rows)
        assertEquals(rows, cache.get(binding))
        assertEquals(null, cache.get(binding.copy(revision = "v2")))
        assertEquals(null, cache.get(binding.copy(frame = "other")))
        assertEquals(null, cache.get(binding.copy(uri = "other")))
        cache.clear()
        assertEquals(null, cache.get(binding))
        cache.remember(binding, List(2049) { rows.single() })
        assertEquals(null, cache.get(binding))
    }

    @Test fun draftSelectionUsesTheCurrentFrameAndSkipsCollapsedLines() {
        val raw = """[{"handle":"AF","kind":0,"points":[[12,24],[16,30]],"color":30,"height":0},
            {"handle":"B0","kind":0,"points":[[12,24],[12,24]],"color":30,"height":0}]"""
        val row = readDraftCatalog(raw, 10.0, 20.0, 2.0).single()
        assertEquals(175L, row.handle)
        assertEquals(listOf(MeasurePoint(1.0, 2.0), MeasurePoint(3.0, 5.0)), row.command.points)
        assertEquals(30, row.command.color)
        assertEquals(true, runCatching { readDraftCatalog(raw, 0.0, 0.0, 0.0) }.isFailure)
    }

    @Test fun dwgColors() {
        assertEquals(listOf(1,2,3,4,5,6,30,40,110,150,200,230,7,8,9), markupPalette)
        assertEquals(listOf(0xff0000,0xffff00,0x00ff00,0x00ffff,0x0000ff,0xff00ff,0xff7f00,
            0xffbf00,0x00ff7f,0x007fff,0xbf00ff,0xff007f,0xffffff,0x808080,0xc0c0c0),
            markupPalette.map { markupColor(it).toArgb() and 0xffffff })
    }
}
