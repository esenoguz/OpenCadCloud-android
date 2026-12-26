package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cleanupOnlyRemovesReproducibleArtifacts() {
        val root = temp.newFolder()
        val folder = SceneCache.workspace(root, "dwg-v64-test")
        val key = "a".repeat(64)
        val scene = File(folder, "$key.scene").apply { writeText("scene") }
        val drawing = File(folder, "$key.dwg").apply { writeText("drawing") }
        val draft = File(root, "drawing-drafts").apply { writeText("draft") }
        SceneCache.clearGenerated(root)
        assertFalse(scene.exists())
        assertEquals("drawing", drawing.readText())
        assertEquals("draft", draft.readText())
        Files.createLink(File(folder, "second.dwg").toPath(), drawing.toPath())
        assertEquals(12L, DrawingStorage().bytes(root))
    }
}
