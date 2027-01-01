package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingDownloadScratchTest {
    @get:Rule val cache = TemporaryFolder()

    @Test fun expiresOnlyOldDownloadsAndSidecarsFromOtherProcesses() {
        val current = DrawingDownloadScratch.create(cache.root)
        val folder = current.parentFile!!
        val now = 1700000000000L
        val cutoff = now - 86_400_000L
        val name = "download-${UUID.randomUUID()}-123.dwg"
        fun sample(path: File, stamp: Long = cutoff) = path.apply {
            writeText("fixture")
            check(setLastModified(stamp))
        }
        val expired = sample(File(folder, name))
        val orphan = sample(File(folder, name.replace("123.dwg", "321.dwg.cad.json")))
        val preserved = listOf(
            sample(current), sample(File(current.path + ".cad.json")),
            sample(File(folder, "$name.cad.json"), cutoff + 5000),
            sample(File(folder, "unrelated.dwg")), sample(File(cache.root, name)),
        )
        DrawingDownloadScratch.expire(cache.root, now)
        assertFalse(expired.exists())
        assertFalse(orphan.exists())
        preserved.forEach { assertEquals("fixture", it.readText()) }
    }

    @Test fun doesNotFollowDirectoryOrFileLinks() {
        val folder = DrawingDownloadScratch.create(cache.root).parentFile!!
        val external = cache.newFolder()
        val target = File(external, "download-${UUID.randomUUID()}-123.dwg")
        target.writeText("fixture")
        check(target.setLastModified(100000L))
        val link = File(folder, target.name)
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(e)
        }
        DrawingDownloadScratch.expire(cache.root)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        val other = cache.newFolder()
        Files.createSymbolicLink(File(other, folder.name).toPath(), external.toPath())
        DrawingDownloadScratch.expire(other)
        assertTrue(target.exists())
    }
}
