package com.opencadcloud.bench

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun interruptedJobRequiresVerifiedManifestAndMatchingOutput() {
        val job = temporary.newFolder()
        val output = File(job, "output.dwg").apply { writeText("AC1032synthetic") }
        assertNull(DrawingRecovery.candidate(job, original = false))
        val manifest = File(job, "verified.json")
        manifest.writeText("{")
        assertNull(DrawingRecovery.candidate(job, original = false))

        val digest = CadTextGlyphs.sha256(output)
        manifest.writeText(JSONObject().put("target", "content://synthetic/drawing")
            .put("sha256", digest).toString())
        val candidate = requireNotNull(DrawingRecovery.candidate(job, original = false))
        assertEquals(digest, candidate.verify())
        output.appendText("changed")
        assertThrows(IllegalStateException::class.java) { candidate.verify() }
        File(job, "recovered").writeText(digest)
        assertNull(DrawingRecovery.candidate(job, original = false))
    }

    @Test fun legacyRecoveryRequiresCompletedProviderBackupAndValidSignature() {
        val folder = temporary.newFolder()
        val original = File(folder, "original.dwg").apply { writeText("AC1015synthetic") }
        assertNull(DrawingRecovery.candidate(folder, original = true))
        File(folder, "target.txt").writeText("content://synthetic/source")
        val candidate = requireNotNull(DrawingRecovery.candidate(folder, original = true))
        assertNull(candidate.digest)
        assertEquals(CadTextGlyphs.sha256(original), candidate.verify())
        assertNull(DrawingRecovery.candidate(folder, original = false))
        original.writeText("broken")
        assertThrows(IllegalArgumentException::class.java) { candidate.verify() }
        File(folder, "verified.json").writeText("broken")
        assertNull(DrawingRecovery.candidate(folder, original = true))
    }

    @Test fun missingProviderDoesNotExposePathsOrHideRecoveryInstructions() {
        val missing = java.io.FileNotFoundException("Missing file for primary:Download/test.dwg")
        assertEquals("Orijinal dosya okunamıyor.", DrawingSaveFallback.reason(missing))
        assertEquals("Kaynak konuma yazılamadı.", DrawingSaveFallback.reason(SecurityException("private URI")))
        val recovery = IllegalStateException("Recovery copy available", missing)
        assertEquals(recovery.message, DrawingSaveFallback.reason(recovery))
    }

    @Test fun secondaryExceptionsDoNotStopLaterWorkOrReportFailedPublication() {
        val actions = SaveFollowUps()
        assertEquals("", actions.message(null))
        var enqueued = false
        actions.attempt("Metadata") { error("synthetic") }
        actions.attempt("Metadata") { error("synthetic again") }
        actions.attempt("Queue") { enqueued = true }
        assertTrue(enqueued)
        assertEquals("DWG kaydedildi. Metadata", actions.message(null))
        assertTrue(actions.message("Fallback").endsWith("Fallback Metadata"))
    }
}
