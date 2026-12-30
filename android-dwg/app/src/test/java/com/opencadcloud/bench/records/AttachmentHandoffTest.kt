package com.opencadcloud.bench

import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentHandoffTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun keepsSuccessfulCopyAndCleansOnlyFailedAttempts() = runBlocking {
        val cache = folder.newFolder()
        openSharedAttachment(cache, "test.pdf", { it.writeText("original") }) {
            assertEquals("test.pdf", it.name)
        }
        val root = cache.resolve("shared-drawings")
        val kept = root.listFiles()!!.single()
        for (failDownload in listOf(true, false)) {
            try {
                openSharedAttachment(cache, "test.pdf", {
                    it.writeText("partial")
                    if (failDownload) throw IOException()
                }) { throw IOException() }
                fail()
            } catch (_: IOException) {
                assertEquals(kept, root.listFiles()!!.single())
                assertEquals("original", kept.resolve("test.pdf").readText())
            }
        }
    }

    @Test fun expiresOnlyOldAttachmentCopies() = runBlocking {
        val cache = folder.newFolder()
        openSharedAttachment(cache, "old.pdf", { it.writeText("copy") }) {}
        val root = cache.resolve("shared-drawings")
        val old = root.listFiles()!!.single()
        val now = System.currentTimeMillis()
        val expired = now - 25L * 3600000
        assertTrue(old.resolve("old.pdf").setLastModified(expired))
        assertTrue(old.setLastModified(expired))
        val drawings = root.resolve("snapshots").apply { mkdir() }
        val original = drawings.resolve("original.dwg").apply { writeText("keep") }
        assertTrue(original.setLastModified(expired))
        assertTrue(drawings.setLastModified(expired))
        openSharedAttachment(cache, "new.pdf", { it.writeText("recent") }) {}
        expireSharedAttachments(cache, now)
        assertFalse(old.exists())
        assertEquals("keep", original.readText())
        assertEquals("recent", root.listFiles()!!.single { it != drawings }.resolve("new.pdf").readText())
    }

    @Test fun cancellationAfterDownloadRemovesOnlyOwnedCopy() = runBlocking {
        val cache = folder.newFolder()
        val job = launch {
            val worker = coroutineContext.job
            openSharedAttachment(cache, "..", {
                assertEquals("attachment", it.name)
                it.writeText("partial")
                worker.cancel()
            }) { fail("cancelled handoff") }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(cache.resolve("shared-drawings").listFiles()!!.isEmpty())
    }
}
