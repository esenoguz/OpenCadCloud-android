package com.opencadcloud.bench

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class LayerScenesTest {
    @Test fun pendingSelectionDoesNotChangeCommittedSnaps() {
        val gpu = GpuLayers(intArrayOf(1, 2), listOf(listOf("10"), listOf("20")), ordered = true)
        val pending = gpu.previewPalette(setOf("10"))
        assertEquals(false, pending.contentEquals(gpu.palette))
        assertEquals(true, gpu.visible(0))
        assertEquals(0L, gpu.version)
        gpu.update(setOf("10"))
        assertEquals(true, pending.contentEquals(gpu.palette))
        assertEquals(false, gpu.visible(0))
        assertEquals(true, gpu.visible(1))
    }
    @Test fun switchingTabsRequiresACompatibleVerifiedDefaultPacket() {
        val gpu = GpuLayers(intArrayOf(1), listOf(listOf("10")), ordered = true)
        val hide = LayerVisibility(mapOf("10" to false))
        assertEquals(true, canReuseDefaultLayers(hide, gpu, layers))
        assertEquals(false, canReuseDefaultLayers(hide, null, layers))
        assertEquals(false, canReuseDefaultLayers(hide, gpu, layers.drop(1)))
        assertEquals(false, canReuseDefaultLayers(LayerVisibility(mapOf("42" to true)), gpu, layers))
        val blocked = GpuLayers(intArrayOf(1), listOf(listOf("10")), setOf("10"), true)
        assertEquals(false, canReuseDefaultLayers(hide, blocked, layers))
    }
    private val layers = listOf(
        DwgLayer("10", "0", true),
        DwgLayer("42", "Floor", false),
        DwgLayer("32", "Grid", false),
    )

    @Test fun preparationIncludesHiddenLayersWithoutChangingTheInitialSelection() {
        val all = LayerVisibility().change(layers, true)
        assertEquals("+32,+42;1.5,-4.0,10.0", all.specification("1.5:-4.0:10.0"))
        assertEquals(setOf("32", "42"), LayerVisibility().hiddenIds(layers))
    }

    @Test fun onlyDifferencesOutsideTheSameTraversalAreReusable() {
        val parentOff = mapOf("10" to false)
        val childOn = parentOff + ("42" to true)
        assertEquals(true, sameLayerGeometry(parentOff, childOn, setOf("42")))
        assertEquals(true, sameLayerGeometry(childOn, parentOff, setOf("42")))
        assertEquals(false, sameLayerGeometry(parentOff, mapOf("42" to true), setOf("42")))
        assertEquals(false, sameLayerGeometry(emptyMap(), mapOf("42" to true), emptySet()))
        assertEquals(false, sameLayerGeometry(childOn, parentOff + ("42" to false), emptySet()))
    }

    @Test fun previewChecksTheDecodedBaseAndNeverAppliesTheSelection() {
        val gpu = GpuLayers(intArrayOf(12), listOf(listOf("10")), setOf("42", "32"), ordered = true)
        val base = mapOf("32" to true)
        val hide = LayerVisibility(base + ("10" to false), photos = false)
        val showHidden = LayerVisibility(hide.overrides + ("42" to true))
        val unsupported = LayerVisibility(mapOf("10" to false))
        assertEquals(true, canShowLayers(base, hide, emptySet(), gpu))
        assertEquals(true, canShowLayers(base, LayerVisibility(base, tasks = false), emptySet(), gpu))
        assertEquals(false, canShowLayers(base, showHidden, setOf("42"), gpu))
        assertEquals(false, canShowLayers(base, unsupported, emptySet(), gpu))
        assertEquals(true, gpu.visible(0))
        assertEquals(0L, gpu.version)

        val legacy = GpuLayers(intArrayOf(12), listOf(listOf("10")))
        assertEquals(false, canShowLayers(base, hide, emptySet(), legacy))
        assertEquals(false, canShowLayers(base, hide, emptySet(), null))
        assertEquals(true, canShowLayers(base, hide, setOf("10"), null))
    }

    @Test fun warmupSkipsPaletteSelectionsBeforeLimitingWorkers() {
        val app = DwgLayer("99", "OpenCadCloud", true)
        val inventory = layers + app
        val gpu = GpuLayers(intArrayOf(12), listOf(listOf("99")), setOf("42", "32", "10"), ordered = true)
        val likely = LayerVisibility(mapOf("10" to false))
        val candidates = warmSelections(inventory, likely, 128L shl 20, emptySet()) {
            canShowLayers(emptyMap(), it, emptySet(), gpu)
        }
        assertEquals(listOf(LayerVisibility().change(inventory, true), likely), candidates)
        assertEquals(0L, gpu.version)
    }

    @Test fun anAllOnBackgroundPacketCanHideAndRestoreInitiallyHiddenLayers() {
        val base = LayerVisibility().change(layers, true)
        val gpu = GpuLayers(intArrayOf(1, 2), listOf(listOf("42"), listOf("32")), ordered = true)
        val grid = LayerVisibility(mapOf("32" to true))
        val floor = LayerVisibility(mapOf("42" to true))
        for (selection in listOf(grid, floor, LayerVisibility(), base)) {
            assertEquals(true, canShowLayers(base.overrides, selection, emptySet(), gpu, layers))
            gpu.update(selection.hiddenIds(layers))
            assertEquals(selection.visible(layers[1]), gpu.visible(0))
            assertEquals(selection.visible(layers[2]), gpu.visible(1))
        }
        // Even incomplete mask metadata must not expose geometry absent at decode time.
        assertEquals(false, canShowLayers(grid.overrides, base, setOf("42"), gpu, layers))
        val wallOff = mapOf("10" to false)
        assertEquals(false, canShowLayers(wallOff, LayerVisibility(), emptySet(), gpu, layers))
        val clipped = GpuLayers(intArrayOf(1), listOf(listOf("42")), setOf("32"), ordered = true)
        assertEquals(false, canShowLayers(base.overrides, floor, emptySet(), clipped, layers))
    }

    @Test fun backgroundCacheRequiresTheOrderedPaletteForThisSelectionAndFormat() {
        val spec = "+32,+42;1,2,3"
        fun metadata() = JSONObject(
            """{"dwgReader":"ACadRust","modelScale":3,"modelOriginX":1,"modelOriginY":2,"insunits":0,"segments":1,
               "gpuMaterials":[[42,"32"]],"gpuMasks":["10"],"orderedGpu":true}"""
        ).put("layerFormat", GpuLayers.FORMAT).put("layerSpec", spec).put("exactKey", "key")
        fun valid(report: JSONObject) = validOrderedLayerReport(report, spec, "key")
        assertEquals(true, valid(metadata()))
        for (field in listOf("orderedGpu", "layerFormat", "layerSpec", "gpuMasks", "gpuMaterials", "exactKey")) {
            assertEquals(false, valid(metadata().apply { remove(field) }))
        }
        assertEquals(false, valid(metadata().put("layerFormat", GpuLayers.FORMAT - 1)))
        assertEquals(false, valid(metadata().put("orderedGpu", "true")))
        assertEquals(false, valid(metadata().put("layerSpec", "+42;1,2,3")))
        assertEquals(false, valid(metadata().put("exactKey", "different")))
        assertEquals(false, valid(metadata().put("gpuMasks", org.json.JSONArray("[42]"))))
    }

    @Test fun warmupIsBoundedAndSkipsUnconsultedLayers() {
        val application = DwgLayer("99", "OpenCadCloud", true)
        val inventory = layers + application
        val likely = LayerVisibility(mapOf("10" to false))
        val large = 128L shl 20
        val all = LayerVisibility().change(inventory, true)
        val hideApp = LayerVisibility(mapOf("99" to false))
        assertEquals(listOf(all, hideApp), warmSelections(inventory, likely, large, emptySet()))
        assertEquals(listOf(all, likely), warmSelections(inventory, likely, large, setOf("99")))
        assertEquals(listOf(all, likely), warmSelections(inventory, likely, 1024L, emptySet()))
        assertEquals(listOf(hideApp), warmSelections(listOf(application), hideApp, large, emptySet()))
    }

    @Test fun hintsFollowTheLayerNameAcrossDifferentDocumentHandles() {
        assertEquals(mapOf("42" to true), predictedLayer(layers, layerHint("floor"))?.overrides)
        assertEquals(mapOf("10" to false), predictedLayer(layers, layerHint("0"))?.overrides)
        assertEquals(null, predictedLayer(layers, layerHint("Missing")))
        assertEquals(null, predictedLayer(layers, null))
        assertEquals(mapOf("32" to true), predictedLayer(layers, null, "32")?.overrides)
        assertEquals(mapOf("42" to true), predictedLayer(layers, layerHint("Floor"), "32")?.overrides)
    }
}
