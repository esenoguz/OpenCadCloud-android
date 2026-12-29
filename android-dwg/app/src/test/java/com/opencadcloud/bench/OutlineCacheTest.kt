package com.opencadcloud.bench

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutlineCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun eachSourceHasAnIndependentReadOnlyDestination() {
        val root = temp.root
        val file = OutlineCache.file(root, "a".repeat(64))
        val job = OutlineCache.job(root, file, root)
        assertNull(job.readable())
        assertNotEquals(file, OutlineCache.file(root, "b".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) {
            OutlineCache.job(root, File(root, file.name), root)
        }
        assertThrows(IllegalArgumentException::class.java) { OutlineCache.file(root, "../outside") }
    }

    @Test fun canceledAndEmptyJobsDoNotReplaceExistingCache() {
        val root = temp.root
        val file = OutlineCache.file(root, "c".repeat(64))
        file.parentFile!!.mkdirs()
        val bytes = ByteArray(96) { it.toByte() }
        file.writeBytes(bytes)
        val job = OutlineCache.job(root, file, root)
        assertEquals(file, job.readable())
        job.discard()
        assertFalse(job.commit())
        assertArrayEquals(bytes, file.readBytes())
    }
}
