package com.opencadcloud.bench

import android.content.Context
import java.io.File

/** The cache version covers the on-disk scene, point and curve layouts. */
internal class DrawingCacheManager(private val context: Context) {
    private val noBackupFilesDir = context.noBackupFilesDir
    private val version = "dwg-v72-text-slots"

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

    fun workspace(id: Int, ram: RamScene?, sizeHint: Long): File {
        return if (ram != null) {
            val info = android.app.ActivityManager.MemoryInfo()
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            am.getMemoryInfo(info)
            val allowance = DecoderMemory.budgetMb(info.totalMem, info.availMem, info.threshold,
                0L, 0L, am.isLowRamDevice)
            val inputBytes = sizeHint.takeIf { it in 1..128L * 1024 * 1024 } ?: (128L * 1024 * 1024)
            if (info.lowMemory || allowance * 1048576L < inputBytes + 64L * 1048576)
                throw SceneMemoryException()
            android.util.Log.i("OccRam", "volatile=true freeBytes=${noBackupFilesDir.usableSpace}")
            File(noBackupFilesDir, "volatile-$id")
        } else {
            val root = SceneCache.workspace(noBackupFilesDir, version)
            SceneCache.retireVersions(root.parentFile!!, root)
            root
                .listFiles()
                ?.filter {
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
            root
        }
    }
}
