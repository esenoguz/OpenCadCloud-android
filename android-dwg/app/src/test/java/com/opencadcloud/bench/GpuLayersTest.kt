package com.opencadcloud.bench

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GpuLayersTest {
    @Test fun blockAndOwnLayerMustBothBeVisible() {
        val gpu = GpuLayers(intArrayOf(0xFF0088, 0x123456), listOf(listOf("1", "2"), listOf("2")))
        val initial = gpu.palette
        gpu.update(setOf("1"))
        assertFalse(gpu.visible(0))
        assertTrue(gpu.visible(1))
        assertEquals(0xFF0088, initial[0])
        assertEquals(0x1FF0088, gpu.palette[0])
        assertEquals(0xFF0088, gpu.rgb(0))
        gpu.update(setOf("2"))
        assertFalse(gpu.visible(0))
        assertFalse(gpu.visible(1))
        gpu.update(emptySet())
        assertTrue(gpu.allVisible)
        assertEquals(3L, gpu.version)
    }

    @Test fun coveredGeometryAppearsOnlyWhenAllCoveringMasksAreDisabled() {
        val gpu = GpuLayers(intArrayOf(12), listOf(listOf("1", "!2,3", "!4")))
        assertFalse(gpu.visible(0))
        gpu.update(setOf("3"))
        assertFalse(gpu.visible(0))
        gpu.update(setOf("2", "4"))
        assertTrue(gpu.visible(0))
        gpu.update(setOf("1", "2", "4"))
        assertFalse(gpu.visible(0))
    }

    @Test fun onlyChangedMaskRequiresRegeneration() {
        val gpu = GpuLayers(intArrayOf(0), listOf(listOf("1")), setOf("2"))
        val default = LayerVisibility()
        val hide = LayerVisibility(mapOf("1" to false))
        assertTrue(gpu.canChange(default, hide))
        assertFalse(gpu.canChange(hide, LayerVisibility(mapOf("2" to true))))
    }

    @Test fun orderedSwitchingRequiresAnExplicitBooleanAndAMaskArray() {
        val report = JSONObject("""{"gpuMaterials":[[42,"10"]]}""")
        fun palette() = requireNotNull(GpuLayers.read(report))
        assertFalse(palette().ordered)
        report.put("orderedGpu", true)
        assertFalse(palette().ordered)
        report.put("gpuMasks", org.json.JSONArray())
        assertTrue(palette().ordered)
        assertFalse(palette().needsDecoder)
        report.put("orderedGpu", "true")
        assertFalse(palette().ordered)
        report.remove("orderedGpu")
        assertFalse(palette().ordered)
        assertEquals(42, palette().rgb(0))
    }

    @Test fun returningToDefaultVisibilityRestoresSnappingWithOmittedLayers() {
        val gpu = GpuLayers(intArrayOf(12), listOf(listOf("10")), setOf("42"), ordered = true)
        val inventory = listOf(DwgLayer("10", "0", true), DwgLayer("42", "Floor", false))
        val original = gpu.palette
        val hidden = LayerVisibility().change(inventory, false)
        gpu.update(hidden.hiddenIds(inventory))
        assertFalse(gpu.visible(0))
        assertEquals(0, gpu.visibility.get(0).toInt())
        gpu.update(LayerVisibility().hiddenIds(inventory))
        assertSame(original, gpu.palette)
        assertTrue(gpu.allVisible)
        assertEquals(1, gpu.visibility.get(0).toInt())
        assertEquals(2L, gpu.version)
    }
}
