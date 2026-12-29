package com.opencadcloud.bench

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun writableFallbackNeverMutatesThePrivateRecoveryOutput() {
        val job = temporary.newFolder(java.util.UUID.randomUUID().toString())
        val output = File(job, "output.dwg").apply { writeText("AC1032synthetic") }
        val hash = CadTextGlyphs.sha256(output)
        val store = LocalDrawings(temporary.newFolder())
        val indexed = independentDrawingName("test.dwg", job.name)
        for (name in listOf(null, indexed)) {
            val result = DrawingSaveFallback.commitOrKeepLocal(output, hash, "test.dwg", store, name) {
                throw java.io.FileNotFoundException()
            }
            val local = requireNotNull(result.local)
            if (name != null) assertEquals(name, local.name)
            assertEquals(hash, CadTextGlyphs.sha256(local))
            assertFalse(java.nio.file.Files.isSameFile(output.toPath(), local.toPath()))
            local.writeText("AC1032changed")
            assertEquals(hash, CadTextGlyphs.sha256(output))
        }
        assertThrows(IllegalStateException::class.java) {
            store.saveRecovery("test.dwg", output, hash, indexed)
        }
        assertEquals("AC1032changed", store.recoveryTarget(indexed, hash).readText())
    }

    @Test fun failedFontPublicationLeavesTheIndexedCopyRepairable() {
        val job = temporary.newFolder(java.util.UUID.randomUUID().toString())
        val output = File(job, "output.dwg").apply { writeText("AC1032synthetic") }
        val hash = CadTextGlyphs.sha256(output)
        CadTextGlyphs.sidecar(output).writeText(JSONObject().put("sourceSha256", hash).toString())
        val name = independentDrawingName("test.dwg", job.name)
        val store = LocalDrawings(temporary.newFolder())
        val local = store.saveRecovery("test.dwg", output, hash, name)
        val recovery = DrawingRecovery(output, "content://synthetic/source", hash, false, name)
        val blocked = CadTextGlyphs.sidecar(local)
        assertTrue(blocked.mkdir())
        val actions = SaveFollowUps()
        actions.copyFonts(output, local)
        assertTrue(actions.needsFontRecovery)
        assertTrue(actions.failed)
        assertTrue(blocked.delete())
        assertEquals(hash, recovery.verify())
        assertNull(recovery.publishedCopy(store))
        assertEquals(local, recovery.publishedCopy(store, canRestoreFonts = true))
        val retry = SaveFollowUps()
        retry.copyFonts(output, local)
        assertFalse(retry.needsFontRecovery)
        assertEquals(local, recovery.publishedCopy(store))
    }

    @Test fun publishedGlyphsKeepTheVerifiedRevisionAndReplaceOnlyCompleteFiles() {
        val source = temporary.newFile()
        val target = temporary.newFile()
        val metadata = CadTextGlyphs.sidecar(source)
        val dest = CadTextGlyphs.sidecar(target)
        val hash = CadTextGlyphs.sha256(source)
        metadata.writeText(JSONObject().put("sourceSha256", hash).put("display", JSONObject()).toString())
        val validated = requireNotNull(CadTextGlyphs.matchingMetadata(metadata, hash))
        assertNull(CadTextGlyphs.matchingMetadata(metadata, "other"))
        dest.writeText("previous")
        val previous = File(temporary.root, "previous.json")
        java.nio.file.Files.createLink(previous.toPath(), dest.toPath())
        CadTextGlyphs.copySidecar(source, target)
        assertEquals("previous", previous.readText())
        assertEquals(metadata.readText(), dest.readText())
        metadata.writeText("{")
        assertNull(CadTextGlyphs.matchingMetadata(metadata, hash))
        assertEquals(hash, validated.getString("sourceSha256"))
        assertFalse(temporary.root.listFiles()!!.any { it.extension == "part" })
    }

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

    @Test fun interruptedIndexedPublicationFollowsOnlyItsVerifiedDestination() {
        val job = temporary.newFolder(java.util.UUID.randomUUID().toString())
        val output = File(job, "output.dwg").apply { writeText("AC1024synthetic") }
        val hash = CadTextGlyphs.sha256(output)
        val name = independentDrawingName("Kat 2.dwg", job.name)
        val root = temporary.newFolder()
        val store = LocalDrawings(root)
        val folder = File(root, hash).apply { mkdir() }
        val data = JSONObject().put("target", "content://synthetic/source").put("sha256", hash)
        fun receipt(value: String): DrawingRecovery {
            File(job, "verified.json").writeText(data.put("indexedName", value).toString())
            return requireNotNull(DrawingRecovery.candidate(job, false))
        }
        output.copyTo(File(folder, "unrelated.dwg"))
        val candidate = receipt(name)
        assertNull(candidate.publishedCopy(store))
        val local = output.copyTo(File(folder, name))
        assertEquals(local, candidate.publishedCopy(store))
        assertNull(receipt("unrelated.dwg").publishedCopy(store))
        assertNull(receipt(job.name + "-../unrelated.dwg").publishedCopy(store))
        assertNull(candidate.publishedCopy(LocalDrawings(temporary.newFolder())))
        CadTextGlyphs.sidecar(output).writeText("source")
        assertNull(candidate.publishedCopy(store))
        assertEquals(local, candidate.publishedCopy(store, true))
        CadTextGlyphs.sidecar(local).writeText("changed")
        assertNull(candidate.publishedCopy(store, true))
        CadTextGlyphs.sidecar(local).writeText("source")
        File(job, "restoring").apply { writeText("1234567890abcdef"); assertNull(candidate.publishedCopy(store)); delete() }
        local.writeText("AC1024synthetiX")
        assertNull(candidate.publishedCopy(store))
        assertEquals(hash, candidate.verify())
    }

    @Test fun processRestoreRequiresTheSameSaveAndTabSource() {
        val job = java.util.UUID.randomUUID().toString()
        val name = independentDrawingName("Kat 1.dwg", job)
        val source = "file:///recent/a.dwg"
        val receipt = JSONObject().put("source", source).put("name", name).put("hash", "a".repeat(64))
        assertTrue(IndexedSaveReceipt.matches(receipt, job, source))
        assertFalse(IndexedSaveReceipt.matches(receipt, job, "file:///recent/b.dwg"))
        assertFalse(IndexedSaveReceipt.matches(receipt, java.util.UUID.randomUUID().toString(), source))
        assertFalse(IndexedSaveReceipt.matches(receipt, job.take(8), source))
        assertFalse(IndexedSaveReceipt.matches(receipt.put("name", "$job-../x.dwg"), job, source))
        assertFalse(IndexedSaveReceipt.matches(receipt.put("name", name).put("hash", "bad"), job, source))
    }

    @Test fun providerBackupRequiresReceiptAndMatchingContent() {
        val folder = temporary.newFolder()
        val original = File(folder, "original.dwg").apply { writeText("AC1015synthetic") }
        assertNull(DrawingRecovery.candidate(folder, original = true))
        val hash = CadTextGlyphs.sha256(original)
        File(folder, "verified.json").writeText(JSONObject().put("target", "content://synthetic/source")
            .put("sha256", hash).toString())
        val candidate = requireNotNull(DrawingRecovery.candidate(folder, original = true))
        assertEquals(hash, candidate.verify())
        original.appendText("changed")
        assertThrows(IllegalStateException::class.java) { candidate.verify() }
        assertNull(DrawingRecovery.candidate(folder, original = false))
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
