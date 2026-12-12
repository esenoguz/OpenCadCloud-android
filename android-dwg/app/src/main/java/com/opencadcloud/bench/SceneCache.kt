package com.opencadcloud.bench

import java.io.File

/** Evict complete content-addressed groups, never a single file from a valid scene. */
object SceneCache {
    private val key = Regex("^[a-f0-9]{64}(?:[.].*)?$")
    private val version = Regex("dwg-v[0-9]+-[a-z0-9-]+")

    /** Active decoder files must survive OS cache eviction, and must not enter backups. */
    fun workspace(noBackup: File, engineVersion: String): File {
        require(version.matches(engineVersion)) { "Invalid scene workspace version" }
        val parent = File(noBackup, "drawing-scenes")
        val root = File(parent, engineVersion)
        // Do not follow a redirected workspace outside app-owned no-backup storage.
        if (parent.canonicalFile.parentFile != noBackup.canonicalFile ||
            root.canonicalFile.parentFile != parent.canonicalFile)
            throw java.io.IOException("Invalid scene workspace location")
        if (!root.mkdirs() && !root.isDirectory)
            throw java.io.IOException("Cannot create drawing workspace")
        return root
    }

    /** Retire only generated artifacts from incompatible engine versions. Never DWGs. */
    fun retireVersions(parent: File, current: File) {
        val generated =
            Regex(
                "[a-f0-9]{64}\\.(?:json|scene(?:\\.(?:tiles|preview|fill|snap|raw|phase|part|visible|visiblefill|blocks|tileindex|fillorder|coarse|fine|images))?)"
            )
        parent
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it != current && version.matches(it.name) }
            .forEach { folder ->
                folder
                    .listFiles()
                    .orEmpty()
                    .filter { it.isFile && generated.matches(it.name) }
                    .forEach { it.delete() }
            }
    }

    /** Release only reproducible cache groups when decode workspace needs disk space. */
    fun makeRoom(
        root: File,
        keep: String,
        requiredFree: Long,
        freeBytes: () -> Long = { root.usableSpace },
    ) {
        val groups =
            root
                .listFiles()
                .orEmpty()
                .filter { it.isFile && key.matches(it.name) }
                .groupBy { it.name.take(64) }
        for ((hash, files) in
            groups.entries.sortedBy { it.value.maxOf { f -> f.lastModified() } }) {
            if (freeBytes() >= requiredFree) break
            if (hash == keep) continue
            files.forEach { it.delete() }
        }
    }

    fun touch(root: File, hash: String) {
        val now = System.currentTimeMillis()
        root
            .listFiles()
            .orEmpty()
            .filter { it.name.startsWith(hash + ".") }
            .forEach { it.setLastModified(now) }
    }

    fun trim(root: File, keep: String, budget: Long) {
        val groups =
            root
                .listFiles()
                .orEmpty()
                .filter { it.isFile && key.matches(it.name) }
                .groupBy { it.name.take(64) }
        var total = groups.values.sumOf { files -> files.sumOf { it.length() } }
        for ((hash, files) in
            groups.entries.sortedBy { it.value.maxOf { f -> f.lastModified() } }) {
            if (total <= budget) break
            if (hash == keep) continue
            for (f in files) {
                val bytes = f.length()
                if (f.delete()) total -= bytes
            }
        }
    }
}
