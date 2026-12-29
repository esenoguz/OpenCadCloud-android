package com.opencadcloud.bench

import android.os.SystemClock
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONException
import org.json.JSONObject

/** One open request. Verification overlaps staging, but only the staged content key
 * can authorize reuse. A URI, file length or name is never proof of identity. */
internal class SceneLookup(
    private val root: File,
    private val verifier: ExecutorService,
    private val candidate: String?,
    private val active: () -> Boolean,
) {
    companion object {
        fun cacheKey(source: String, spec: String) =
            layerCacheKey(source, "ordered-xclip2-v${GpuLayers.FORMAT}/$spec")
    }

    data class Packet(
        val key: String,
        val directory: SceneDirectory,
        val verification: Future<Pair<JSONObject?, Long>>?,
    )

    private val cancelled = AtomicBoolean(false)
    private val early = candidate?.let { verify(SceneDirectory(root, it), true, "") }

    fun cancelSpeculation() = cancelled.set(true)

    private fun verify(directory: SceneDirectory, speculative: Boolean, expected: String) =
        verifier.submit<Pair<JSONObject?, Long>> {
            val begin = SystemClock.elapsedRealtime()
            val raw = directory.read { active() && !(speculative && cancelled.get()) }
            val report = raw?.let { parseReport(it, expected) }
            report to (SystemClock.elapsedRealtime() - begin)
        }

    private fun parseReport(raw: String, expected: String): JSONObject? = try {
        JSONObject(raw).takeIf {
            it.has("layers") && it.has("gpuMaterials") && it.has("gpuMasks") &&
                it.optBoolean("orderedGpu") && it.optInt("layerFormat") == GpuLayers.FORMAT &&
                it.optString("layerSpec") == expected && SceneCache.validReport(it::opt)
        }
    } catch (_: JSONException) {
        null
    }

    private fun verifiedPacket(key: String, directory: SceneDirectory, expected: String) =
        SceneCache.verifiedTask(candidate, key, early.takeIf { expected.isEmpty() }) {
            cancelSpeculation()
            verify(directory, false, expected)
        }

    fun resolve(
        sourceKey: String,
        layerSpec: String,
        visibility: LayerVisibility,
        tryDefault: Boolean,
        bypassCache: Boolean,
        warmOnMiss: Boolean,
        prepareDecoder: () -> Unit,
    ): Packet {
        val defaultKey = cacheKey(sourceKey, "")
        if (tryDefault && !bypassCache && layerSpec.isNotEmpty()) {
            val directory = SceneDirectory(root, defaultKey)
            val task = verifiedPacket(defaultKey, directory, "")
            val report = task.get().first
            val reusable = report != null && try {
                canReuseDefaultLayers(visibility, GpuLayers.read(report), report.drawingLayers())
            } catch (_: JSONException) {
                false
            }
            if (reusable) return Packet(defaultKey, directory, task)
        }
        val key = if (layerSpec.isEmpty()) defaultKey else cacheKey(sourceKey, layerSpec)
        val directory = SceneDirectory(root, key)
        if (warmOnMiss && !File(root, "$key.occ").exists()) prepareDecoder()
        val task = if (bypassCache) null else verifiedPacket(key, directory, layerSpec)
        return Packet(key, directory, task)
    }
}
