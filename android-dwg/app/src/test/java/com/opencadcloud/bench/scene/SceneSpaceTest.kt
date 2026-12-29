package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SceneSpaceTest {
    @Test fun pressureNeverDeletesUnknownFilesWithDigestNames() {
        val root = Files.createTempDirectory("occ-pressure").toFile()
        try {
            val hash = "b".repeat(64)
            val protected = listOf("", ".dwg", ".scene.dwg", ".scene.other", ".bak", ".edited")
                .map { File(root, hash + it).apply { writeText("original") } }
            val disposable = listOf(".occ", ".bvh", ".scene.tiles.part", ".scene.preview", ".scene.fillorder")
                .map { File(root, hash + it).apply { writeText("cache") } }
            SceneCache.makeRoom(root, "a".repeat(64), 1024) { 0L }
            assertTrue(disposable.none { it.exists() })
            protected.forEach { assertEquals("original", it.readText()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun alternatingLargeCachedDrawingsKeepsBothUntilSpaceIsNeeded() {
        val root = Files.createTempDirectory("occ-switch").toFile()
        try {
            val keys = listOf("a".repeat(64), "b".repeat(64))
            val groups = keys.map { key ->
                listOf(".occ", ".scene.tiles").map { File(root, key + it).apply { writeBytes(ByteArray(10)) } }
            }
            for (key in keys) SceneCache.makeRoom(root, key, requiredFree = 100, budget = 20) { 500 }
            assertTrue(groups.flatten().all { it.isFile })
            SceneCache.makeRoom(root, keys.last(), requiredFree = 100, budget = 20) { 0 }
            assertTrue(groups.first().none { it.exists() })
            assertTrue(groups.last().all { it.isFile })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun combinedBudgetAndSpaceStopAfterOldestCompleteGroup() {
        val root = Files.createTempDirectory("occ-budget").toFile()
        try {
            fun item(name: String, stamp: Long) = File(root, name).apply {
                writeBytes(ByteArray(10))
                check(setLastModified(stamp))
            }
            val active = "a".repeat(64)
            val old = "b".repeat(64)
            val current = item(active + ".scene", 1000)
            val index = item(old + ".occ", 2000)
            val tiles = item(old + ".scene.tiles", 2000)
            val latest = item("c".repeat(64) + ".scene", 3000)
            val source = item(old + ".dwg", 1000)
            SceneCache.makeRoom(root, active, requiredFree = 100, budget = 20) { 500 }
            assertFalse(index.exists())
            assertFalse(tiles.exists())
            assertTrue(current.exists() && latest.exists() && source.exists())
            SceneCache.makeRoom(root, active, requiredFree = 100, budget = 20) { 0 }
            assertFalse(latest.exists())
            assertTrue(current.exists() && source.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun evictionStopsAtBudgetAndKeepsActiveDrawing() {
        val root = Files.createTempDirectory("occ-scene-test").toFile()
        try {
            val live = "a".repeat(64)
            val old = "b".repeat(64)
            val fresh = "c".repeat(64)
            fun file(name: String, at: Long) = File(root, name).apply {
                writeText("sample")
                check(setLastModified(at))
            }
            val current = file(live + ".scene", 1000)
            val cache = file(old + ".scene", 2000)
            val index = file(old + ".json", 2000)
            val recent = file(fresh + ".scene", 3000)
            val source = file("drawing.dwg", 1000)
            SceneCache.makeRoom(root, live, 1024) { 1024 }
            assertTrue(cache.isFile)
            SceneCache.makeRoom(root, live, 1024) { if (cache.exists()) 0 else 1024 }
            assertFalse(cache.exists())
            assertFalse(index.exists())
            assertTrue(recent.isFile)
            SceneCache.makeRoom(root, live, 1024) { 0 }
            assertTrue(current.isFile)
            assertTrue(source.isFile)
            assertFalse(recent.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
