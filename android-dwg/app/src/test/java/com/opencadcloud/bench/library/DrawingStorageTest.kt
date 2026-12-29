package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fallbackPublishesOnlyTheVerifiedRevision() {
        val source = temp.newFile().apply { writeText("verified revision") }
        val dir = temp.newFolder()
        val target = File(dir, "copy.dwg")
        val hash = CadTextGlyphs.sha256(source)
        source.writeText("changed revision")
        assertThrows(IllegalStateException::class.java) { publishDrawingCopy(source, target, hash) }
        assertTrue(dir.listFiles()!!.isEmpty())
        source.writeText("verified revision")
        publishDrawingCopy(source, target, hash)
        assertArrayEquals(source.readBytes(), target.readBytes())
        source.writeText("later revision")
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            publishDrawingCopy(source, target, CadTextGlyphs.sha256(source))
        }
        assertEquals(hash, CadTextGlyphs.sha256(target))
        assertEquals(listOf(target), dir.listFiles()!!.toList())
    }

    @Test fun replacementRejectsInvalidOutputBeforePublishing() {
        val dir = temp.newFolder()
        val target = File(dir, "drawing.dwg").apply { writeText("original") }
        val original = CadTextGlyphs.sha256(target)
        val output = temp.newFile()
        assertThrows(IllegalArgumentException::class.java) {
            MarkupCommit.replaceFile(target, output, original, original)
        }
        output.writeText("modified")
        assertThrows(IllegalStateException::class.java) {
            MarkupCommit.replaceFile(target, output, original, original)
        }
        assertEquals(original, CadTextGlyphs.sha256(target))
        assertEquals(listOf(target), dir.listFiles()!!.toList())
    }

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
