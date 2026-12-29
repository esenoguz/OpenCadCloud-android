package com.opencadcloud.bench

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TabSceneCacheTest {
    @get:Rule val root = TemporaryFolder()
    private val cache = TabSceneCache()
    private val budget = 64L shl 20

    @Test fun suspendedGeometrySharesTheCurrentBudgetAndPreservesHeadroom() {
        val mb = 1L shl 20
        val tab = InactiveTab(PreviewSource(File("a"), "target", "scene"), 1, 320 * mb)
        assertEquals(384 * mb, InactiveTab.limit(768 * mb))
        assertEquals(0L, InactiveTab.limit(64 * mb))
        assertEquals(192 * mb, tab.remaining(512 * mb, 64 * mb))
        assertNull(tab.remaining(512 * mb, 64 * mb + 1))
        assertNull(tab.remaining(440 * mb, 0L))
        assertNull(tab.copy(bytes = 400 * mb).remaining(768 * mb, 0L))
        assertNull(tab.remaining(768 * mb, Long.MAX_VALUE))
    }

    @Test fun coversRequireTheSameSourceTargetSceneAndCamera() {
        val previews = TabPreviews()
        val source = PreviewSource(File("a"), "target", "scene-key")
        val slot = previews.capture(source)
        assertSame(slot, previews.find(source))
        assertNull(previews.find(source.copy(file = File("b"))))
        assertNull(previews.find(source.copy(target = "another")))
        assertNull(previews.find(source.copy(sceneKey = "edited")))
        previews.capture(source.copy(file = File("b")))
        val third = source.copy(file = File("c"))
        previews.capture(third)
        assertNull(previews.find(source))
        previews.retain(emptySet())
        assertNull(previews.find(third))
        slot.frame = null
        assertNull(previews.find(source))
        val pose = DrawingTransform(1080, 2400, 2f, .25f, -.5f)
        val view = checkNotNull(DrawingViewport.capture(pose, 352.0, 415.0, 1.5))
        val restored = checkNotNull(view.restore(352.0, 415.0, 1.5))
        assertTrue(pose.matchesViewport(restored))
        assertFalse(pose.copy(zoom = 3f).matchesViewport(restored))
        assertFalse(pose.copy(panX = .251f).matchesViewport(restored))
        assertFalse(pose.matchesViewport(Triple(Double.NaN, 0.0, 1f)))
    }

    private fun put(n: Int): TabScene {
        val folder = root.newFolder("drawing$n")
        val directory = SceneDirectory(folder, "a".repeat(64))
        directory.retainedFiles().forEach { it.writeText("mapped") }
        val file = File(folder,"sample.dwg").apply { writeText("version$n") }
        val scene = RenderScene(ByteBuffer.allocate(0),listOf(emptyList()))
        val entry = TabScene(scene,SnapIndex(ByteBuffer.allocate(0)),"{}",file,file.path,CadTextGlyphs.sha256(file),null)
        cache.put(entry,directory,file,budget)
        return entry
    }
    private fun get(row: TabScene, limit: Long = budget) = cache.get(row.original,row.target,limit)

    @Test fun changedDwgFontOrSceneCannotReturnStaleGeometry() {
        val changed = put(5)
        val modified = java.nio.file.Files.getLastModifiedTime(changed.original.toPath())
        changed.original.writeText("version6")
        java.nio.file.Files.setLastModifiedTime(changed.original.toPath(), modified)
        assertNull(get(changed))
        val one = put(1)
        assertSame(one,get(one))
        one.original.appendText("edited")
        assertNull(get(one))
        val two = put(2)
        CadTextGlyphs.sidecar(two.original).writeText("{}")
        assertNull(get(two))
        val three = put(3)
        File(three.original.parentFile,"a".repeat(64)+".scene.snap").delete()
        assertNull(get(three))
        val four = put(4)
        assertNull(cache.get(four.original,"other",budget))
    }

    @Test fun closeAndMemoryPressureReleaseLeastRecentlyUsed() {
        val one = put(1)
        val two = put(2)
        val three = put(3)
        assertSame(one,get(one))
        assertSame(one,get(one,25L shl 20))
        assertNull(get(two))
        assertSame(three,get(three))
        cache.retain(setOf(three.original))
        assertNull(get(one))
        assertSame(three,get(three))
        assertNull(get(three,0))
        assertEquals(0L, TabSceneCache.budget(budget,budget,true))
        assertEquals(0L, TabSceneCache.budget(budget,12L shl 20,false))
    }
}
