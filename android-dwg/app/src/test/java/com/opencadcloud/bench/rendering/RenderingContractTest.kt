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
        cache.remember(binding, rows, "[]")
        assertEquals("[]", cache.snapshot(binding))
        assertEquals(null, cache.snapshot(binding.copy(revision = "v2")))
        assertEquals(null, cache.snapshot(binding.copy(uri = "other")))
        assertEquals(null, cache.snapshot(binding.copy(frame = "other")))
        assertEquals(rows, cache.get(binding))
        assertEquals(null, cache.get(binding.copy(revision = "v2")))
        assertEquals(null, cache.get(binding.copy(frame = "other")))
        assertEquals(null, cache.get(binding.copy(uri = "other")))
        cache.clear()
        assertEquals(null, cache.snapshot(binding))
        assertEquals(null, cache.get(binding))
        cache.remember(binding, List(2049) { rows.single() })
        assertEquals(null, cache.get(binding))
    }

    @Test fun draftSelectionPreservesSavedDimensionPlacement() {
        val raw = """[
            {"handle":"64","kind":4,"points":[[0,0],[30,40]],"dimensionPoint":[50,20],"height":5,"color":3},
            {"handle":"65","kind":3,"points":[[0,0],[30,40]],"dimensionPoint":[15,70],"height":5,"color":3}
        ]"""
        val (aligned, linear) = readDraftCatalog(raw, 10.0, 20.0, 2.0).map { it.command }
        val start = aligned.dimensionEnds().first
        assertEquals(6.2, start.x, 1e-10)
        assertEquals(-18.4, start.y, 1e-10)
        assertEquals(MeasurePoint(-5.0, 25.0), linear.dimensionEnds().first)
        val restored = DraftSession.command(DraftSession.command(aligned))!!
        assertEquals(aligned, restored)
        assertEquals(true, restored.copy(color = 1).payload(10.0, 20.0, 2.0).trim().endsWith("50.0 20.0"))
    }

    @Test fun draftSelectionPreservesExactCoordinatesAfterRecoveryAndDrag() {
        val raw = """[{"handle":"64","kind":4,"points":[[0,0],[30,40]],
            "dimensionPoint":[50,20],"height":5,"color":3}]"""
        val saved = readDraftCatalog(raw, 57.0, 29.0, 100.0).single().command.copy(color = 4)
        val expected = "4 0 5.0 3 0.0 0.0 30.0 40.0 50.0 20.0"
        assertEquals(expected, saved.payload(57.0, 29.0, 100.0).trim())
        val binding = DraftBinding("file", "a", "57:29:100")
        val state = org.json.JSONObject().put("command", DraftSession.command(saved))
        val restored = DraftSession.restore(binding.copy(revision = "b", frame = "29:57:100"),
            DraftSession.wrap(binding, state), """{"from":"a","to":"b","submitted":[]}""")!!
        val draft = DraftSession.command(restored.getJSONObject("command"))!!
        assertEquals(MeasurePoint(0.21, -0.37), draft.dimensionPoint)
        assertEquals(expected, draft.payload(29.0, 57.0, 100.0).trim())
        val moved = draft.copy(points = listOf(draft.points.first().copy(x = 0.0), draft.points.last()))
        assertEquals("4 0 5.0 3 29.0 0.0 30.0 40.0 50.0 20.0", moved.payload(29.0, 57.0, 100.0).trim())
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

    @Test fun draftSelectionTracksDecimalLayerHandlesAcrossVisibilityChanges() {
        val raw = """[
            {"handle":"4F","layerHandle":"78","kind":0,"points":[[1,2],[3,4]],"color":7,"height":0},
            {"handle":"4E","layerHandle":"79","kind":0,"points":[[1,2],[3,4]],"color":1,"height":0},
            {"handle":"50","kind":0,"points":[[1,2],[3,4]],"color":1,"height":0},
            {"handle":"51","layerHandle":"0","kind":0,"points":[[1,2],[3,4]],"color":1,"height":0}
        ]"""
        val entries = readDraftCatalog(raw, 0.0, 0.0, 1.0)
        val layers = listOf(DwgLayer("78", "First", true), DwgLayer("79", "Second", true))
        fun shown(visibility: LayerVisibility): List<Long> {
            val hidden = layers.filterNot(visibility::visible).map { it.id }.toSet()
            return entries.filter { it.visibleOn(hidden) }.map { it.handle }
        }
        val hideFirst = LayerVisibility().change(layers.take(1), false)
        assertEquals(listOf(0x4eL), shown(hideFirst))
        assertEquals(listOf(0x4fL), shown(LayerVisibility().change(layers.takeLast(1), false)))
        assertEquals(emptyList<Long>(), shown(hideFirst.change(layers, false)))
        assertEquals(listOf(79L, 78L, 80L, 81L), shown(hideFirst.change(layers, true)))
    }

    @Test fun dwgColors() {
        assertEquals(listOf(1,2,3,4,5,6,30,40,110,150,200,230,7,8,9), markupPalette)
        assertEquals(listOf(0xff0000,0xffff00,0x00ff00,0x00ffff,0x0000ff,0xff00ff,0xff7f00,
            0xffbf00,0x00ff7f,0x007fff,0xbf00ff,0xff007f,0xffffff,0x808080,0xc0c0c0),
            markupPalette.map { markupColor(it).toArgb() and 0xffffff })
    }
}
