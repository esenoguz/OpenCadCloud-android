package com.opencadcloud.bench

import android.app.ActivityManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executor
import org.json.JSONObject

/** Worker-side preparation. Only a fully prepared scene can reach the surface. */
internal class RendererController(
    private val am: ActivityManager,
    private val output: File,
    private val ram: RamScene?,
    private val ramSource: SceneInput?,
    private val verifier: Executor,
    private val active: () -> Boolean,
) {
    data class Prepared(val data: RenderScene, val snaps: SnapIndex, val early: VulkanScene?)

    fun loadScene(memory: android.app.ActivityManager.MemoryInfo) =
        RenderScene.read(
            File(output.path + ".tiles"),
            DecoderMemory.sceneBytes(
                memory.totalMem, memory.availMem, memory.threshold, am.isLowRamDevice,
            ),
            NativeEngine::coolMapping,
            ramSource,
        )

    fun prepare(
        json: JSONObject, cached: Boolean, mapped: RenderScene?, directory: SceneDirectory, quiet: Boolean,
    ): Prepared {
        val memory = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(memory)
        require(!memory.lowMemory) { "Görüntü için yeterli boş RAM yok." }
        // The isolated decoder releases its process after delivering the final result.
        // Recheck briefly instead of rejecting the scene against that transient
        // overlap.
        fun readScene(): RenderScene {
            val deadline = SystemClock.elapsedRealtime() + 2000
            while (true) {
                if (!active()) throw java.util.concurrent.CancellationException()
                am.getMemoryInfo(memory)
                try {
                    if (cached && mapped != null) {
                        val budget = DecoderMemory.sceneBytes(
                            memory.totalMem, memory.availMem, memory.threshold, am.isLowRamDevice,
                        )
                        if (memory.lowMemory || budget < RenderScene.MIN_SCENE_BYTES) throw SceneMemoryException()
                        return mapped
                    }
                    return loadScene(memory)
                } catch (e: SceneMemoryException) {
                    if (SystemClock.elapsedRealtime() >= deadline) throw e
                    Thread.sleep(100)
                }
            }
        }
        val sceneStart = SystemClock.elapsedRealtime()
        val data = readScene().also { it.markupSlots = json.optJSONObject("markupSlots") }
        data.gpuLayers = GpuLayers.read(json)
        data.unusedLayers = json.optJSONArray("unusedLayers")?.let { ids ->
            buildSet { repeat(ids.length()) { add(ids.getString(it)) } }
        }.orEmpty()
        val sceneReady = SystemClock.elapsedRealtime()
        val points = File(output.path + ".snap")
        val parallelWork = !am.isLowRamDevice &&
            Runtime.getRuntime().availableProcessors() >= 4 &&
            memory.availMem - memory.threshold >= 256L * 1024 * 1024 &&
            (ram?.size(points) ?: points.length()) >= 1024 * 1024
        val parallelSnap = !cached && parallelWork
        val gpuBudget = DecoderMemory.gpuBytes(memory.totalMem, memory.availMem, memory.threshold)
        val packing = if (parallelWork && !quiet && gpuBudget >= 256L * 1024 * 1024)
            VulkanScene.startPacking(data, gpuBudget) { active() } else null
        val snaps: SnapIndex
        val treeHit: Boolean
        val treeMs: Long
        try {
            if (parallelSnap) {
                val treeStart = SystemClock.elapsedRealtime()
                var elapsed = 0L
                snaps = SnapIndex.buildParallel(points, ramSource, data, verifier) {
                    elapsed = SystemClock.elapsedRealtime() - treeStart
                }
                treeHit = false
                treeMs = elapsed
            } else {
                val packed = if (cached) directory.readTree() else null
                snaps = SnapIndex.read(points, packed, ramSource)
                val treeStart = SystemClock.elapsedRealtime()
                treeHit = snaps.attach(data, packed?.takeIf { snaps.gridHit && it.hasRemaining() })
                treeMs = SystemClock.elapsedRealtime() - treeStart
            }
        } catch (failure: Throwable) {
            packing?.handle { _, _ -> Unit }?.join()
            throw failure
        }
        val snapReady = SystemClock.elapsedRealtime()
        val early = packing?.join()
        // Leave off-screen file pages on disk; the GPU cache loads visible ranges.
        json
            .put("ramOnly", ram != null)
            .put("cacheHit", cached)
            .put("gridHit", snaps.gridHit)
            .put("treeHit", treeHit)
            .put("parallelSnap", parallelSnap)
            .put("treeMs", treeMs)
            .put("prefetched", mapped != null)
            .put("sceneReadMs", sceneReady - sceneStart)
            .put("snapIndexMs", snapReady - sceneReady)
            .put("packWaitMs", SystemClock.elapsedRealtime() - snapReady)
        return Prepared(data, snaps, early)
    }
}
