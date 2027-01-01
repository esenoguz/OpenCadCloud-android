package com.opencadcloud.bench

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingPhotoScratchTest {
    @get:Rule val cache = TemporaryFolder()

    @Test fun onlyExpiredPreviousProcessCapturesAreRemoved() {
        val current = DrawingPhotoScratch.create(cache.root)
        val folder = current.parentFile!!
        val now = System.currentTimeMillis()
        val cutoff = now - 86_400_000L
        fun previous(parent: File, time: Long) =
            File.createTempFile("shot-" + UUID.randomUUID() + "-", ".jpg", parent)
                .also { check(it.setLastModified(time)) }
        val expired = previous(folder, cutoff)
        val recent = previous(folder, cutoff + 5000)
        val outside = previous(cache.root, cutoff)
        val unknown = File.createTempFile("other", ".jpg", folder)
        check(current.setLastModified(cutoff))
        check(unknown.setLastModified(cutoff))
        DrawingPhotoScratch.expire(cache.root, now)
        assertFalse(expired.exists())
        listOf(current, recent, outside, unknown).forEach { assertTrue(it.exists()) }
    }
}
