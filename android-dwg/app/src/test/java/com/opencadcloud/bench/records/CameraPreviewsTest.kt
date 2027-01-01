package com.opencadcloud.bench

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CameraPreviewsTest {
    @Test fun closingDuringImportWaitsForCompletion() {
        val previews = CameraPreviews()
        val pending = File.createTempFile("pending", ".jpg")
        val visible = File.createTempFile("visible", ".jpg")
        previews.finish(visible, true)
        assertTrue(visible.exists())
        previews.close()
        assertFalse(visible.exists())
        assertTrue(pending.exists())
        previews.finish(pending, true)
        assertFalse(pending.exists())
    }

    @Test fun failedCaptureIsRemovedWithoutClosingOtherPreviews() {
        val previews = CameraPreviews()
        val failed = File.createTempFile("failed", ".jpg")
        val saved = File.createTempFile("saved", ".jpg")
        previews.finish(saved, true)
        previews.finish(failed, false)
        assertFalse(failed.exists())
        assertTrue(saved.exists())
        previews.close()
        assertFalse(saved.exists())
    }
}
