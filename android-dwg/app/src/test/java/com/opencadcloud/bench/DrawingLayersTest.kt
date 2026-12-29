package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class DrawingLayersTest {
    private val wall = DwgLayer("23", "Dış Duvar", true)
    private val labels = DwgLayer("58", "OpenCadCloud-Text", false)
    private val layers = listOf(wall, labels)

    @Test fun replacementDrawingCannotInheritHandlesOrModelFrame() {
        val view = LayerView(LayerVisibility(mapOf("23" to false)), "old-frame", "first")
        assertSame(view, view.forRevision("first"))
        val replaced = view.forRevision("second")
        assertTrue(replaced.visibility.visible(wall))
        assertEquals("", replaced.specification)
        assertEquals("second", replaced.revision)
    }

    @Test fun searchIncludesHiddenLayersAndPreservesOriginalNames() {
        assertEquals(listOf(labels), layers.matchingLayers(" text "))
        assertEquals(listOf(wall), layers.matchingLayers("DUVAR"))
        assertEquals(layers, layers.matchingLayers(" "))
    }

    @Test fun draftOverrideRequiresAnExplicitlyEnabledKnownSourceLayer() {
        val normal = LayerVisibility()
        val enabled = normal.change(layers, true)
        assertEquals(58L, enabled.draftLayerOverride(labels.id, layers))
        assertEquals(0L, normal.draftLayerOverride(labels.id, layers))
        assertEquals(0L, enabled.draftLayerOverride(labels.id, listOf(wall)))
        assertEquals(0L, enabled.draftLayerOverride(wall.id, layers))
        assertEquals(0L, enabled.change(layers, false).draftLayerOverride(labels.id, layers))
    }

    @Test fun allOnAndOffRespectOriginalFrozenState() {
        val initial = LayerVisibility(issues = false)
        val enabled = initial.change(layers, true)
        assertEquals("+58", enabled.specification(null))
        val hidden = enabled.change(layers, false)
        assertEquals("-23;1.25,-3,20", hidden.specification("1.25:-3:20"))
        assertTrue(layers.none(hidden::visible))
        assertEquals(initial, hidden.change(listOf(wall), true))
    }

    @Test fun pinVisibilityDoesNotInvalidateGeometry() {
        val initial = LayerVisibility()
        val pinsOff = initial.copy(issues = false, tasks = false, photos = false)
        assertEquals("source", layerCacheKey("source", pinsOff.specification("1:2:3")))
        assertTrue(pinsOff.visible(wall))
        assertFalse(pinsOff.visible(labels))
    }

    @Test fun cacheKeyIncludesLayerSelectionAndFrameRegardlessOfClickOrder() {
        fun key(selected: LayerVisibility, frame: String) = layerCacheKey("source", selected.specification(frame))
        val a = LayerVisibility().change(listOf(wall), false).change(listOf(labels), true)
        val b = LayerVisibility().change(listOf(labels), true).change(listOf(wall), false)
        assertEquals(key(a, "1:2:3"), key(b, "1:2:3"))
        assertNotEquals(key(a, "1:2:3"), key(b, "1:2:4"))
        assertNotEquals(key(a, "1:2:3"), key(b.change(layers, true), "1:2:3"))
    }
}
