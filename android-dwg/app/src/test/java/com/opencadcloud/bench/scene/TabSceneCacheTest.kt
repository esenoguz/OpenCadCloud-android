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

    private fun put(n: Int): TabScene {
        val folder = root.newFolder("drawing$n")
        val directory = SceneDirectory(folder, "a".repeat(64))
        directory.retainedFiles().forEach { it.writeText("mapped") }
        val file = File(folder,"sample.dwg").apply { writeText("version$n") }
        val scene = RenderScene(ByteBuffer.allocate(0),listOf(emptyList()))
        val entry = TabScene(scene,SnapIndex(ByteBuffer.allocate(0)),"{}",file,file.path,"hash",null)
        cache.put(entry,directory,file,budget)
        return entry
    }
    private fun get(row: TabScene, limit: Long = budget) = cache.get(row.original,row.target,limit)

    @Test fun changedDwgFontOrSceneCannotReturnStaleGeometry() {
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
