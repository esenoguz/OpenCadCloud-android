package com.opencadcloud.bench

import android.content.Context
import java.io.File

/** The cache version covers the on-disk scene, point and curve layouts. */
internal class DrawingCacheManager(private val context: Context) {
    private val noBackupFilesDir = context.noBackupFilesDir
    private val version = "dwg-v149-import"

    // Run on the serial drawing worker, after scene publication and before the next open.
    // Unlinking generated files leaves the displayed scene's read-only mappings intact.
    fun clearGenerated() = SceneCache.clearGenerated(noBackupFilesDir)

    // Called after display. Retention failures must never invalidate an open drawing.
    fun trim(current: File, key: String, outlines: File): SceneQuota.Usage? {
        return try {
            val main = SceneCache.workspace(noBackupFilesDir, version)
            val layers = File(context.cacheDir, "layer-preparation/exact")
            val base = context.cacheDir.canonicalFile
            if (layers.canonicalFile != File(base, "layer-preparation/exact") ||
                outlines.parentFile!!.canonicalFile != File(base, "dwg-outlines")) return null
            SceneQuota.trim(main, layers, outlines.parentFile!!, current, key, outlines)
        } catch (_: java.io.IOException) {
            android.util.Log.w("OccScene", "Cache cleanup unavailable")
            null
        } catch (_: SecurityException) {
            android.util.Log.w("OccScene", "Cache cleanup denied")
            null
        }
    }

    fun needsRam(sizeHint: Long, hint: String?, quiet: Boolean, ramRetry: Boolean): Boolean {
        var available = noBackupFilesDir.usableSpace
        // Recheck usable space before moving all reader spill files into RAM.
        if (!quiet && !ramRetry && SceneCache.needsRam(available, sizeHint)) {
            try {
                val cache = SceneCache.workspace(noBackupFilesDir, version)
                SceneCache.retireVersions(cache.parentFile!!, cache)
                SceneCache.reclaimForOpen(cache, hint ?: "-", SceneCache.workspaceBytes(sizeHint))
                available = noBackupFilesDir.usableSpace
            } catch (_: java.io.IOException) {
                // The bounded volatile path still works on a full volume.
            }
        }
        return ramRetry || SceneCache.needsRam(available, sizeHint)
    }

    data class Workspace(val root: File, val noRecords: Boolean)

    fun workspace(id: Int, ram: RamScene?, sizeHint: Long): Workspace {
        return if (ram != null) {
            val info = android.app.ActivityManager.MemoryInfo()
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            am.getMemoryInfo(info)
            val allowance = DecoderMemory.budgetMb(info.totalMem, info.availMem, info.threshold,
                0L, 0L, am.isLowRamDevice)
            ram.inputBudget = (allowance.toLong() - 64L) * 1048576L
            if (info.lowMemory || ram.inputBudget < maxOf(1L, sizeHint))
                throw SceneMemoryException()
            if (!BuildConfig.PRODUCTION) android.util.Log.i("OccRam", "volatile=true freeBytes=${noBackupFilesDir.usableSpace}")
            Workspace(File(noBackupFilesDir, "volatile-$id"), true)
        } else {
            val root = SceneCache.workspace(noBackupFilesDir, version)
            SceneCache.retireVersions(root.parentFile!!, root)
            val files = root.listFiles()
            files?.filter {
                    it.name.startsWith("input-") ||
                        it.name.endsWith(".raw") ||
                        it.name.endsWith(".visible") ||
                        it.name.endsWith(".visiblefill") ||
                        it.name.endsWith(".phase") ||
                        it.name.endsWith(".part") ||
                        it.name.endsWith(".coarse") ||
                        it.name.endsWith(".fine")
                }
                ?.forEach { it.delete() }
            Workspace(root, files?.none { it.name.endsWith(".occ") } == true)
        }
    }
}
