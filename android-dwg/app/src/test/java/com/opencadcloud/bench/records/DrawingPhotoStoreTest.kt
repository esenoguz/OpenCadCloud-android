package com.opencadcloud.bench

import java.io.File
import java.io.IOException
import java.io.InputStream
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingPhotoStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    // Exercise real disk and index operations without Android bitmap or provider mocks.
    private fun store(
        account: String = "",
        drawing: String = "content://drawings/site",
        open: (String) -> InputStream = { File(it).inputStream() },
        validated: () -> Unit = {},
    ) = DrawingPhotoStore(temporary.root, account, drawing, open) { copy ->
        require(copy.readText().startsWith("image-"))
        validated()
    }

    private fun source(content: String): File =
        temporary.newFile().apply { writeText(content) }

    @Test
    fun recoveryForksOnlyLivePinsWithoutSharingFilesOrCloudState() {
        val source = store(account = "owner")
        val image = source("image-site")
        val pin = source.add(3.25, -2.0, image.path, 35.0)
        assertTrue(source.markSynced(pin, "revision", "remote"))
        source.remove(source.add(0.0, 0.0, image.path).id)
        val original = source.all()
        val target = "file:///recovery.dwg"
        source.copyForRecovery(target) { it() }
        val recovered = store(account = "owner", drawing = target)
        val copy = recovered.all().single()
        assertEquals(DrawingPhoto(copy.id, pin.x, pin.y, copy.path, pin.angle), copy)
        assertNotEquals(pin.id, copy.id)
        assertNotEquals(pin.path, copy.path)
        assertEquals(image.readText(), File(copy.path).readText())
        assertTrue(store(account = "other", drawing = target).all().isEmpty())
        assertTrue(store(drawing = target).all().isEmpty())
        assertTrue(runCatching { source.copyForRecovery(target) { it() } }.isFailure)
        recovered.remove(copy.id)
        assertEquals(original, source.all())
        assertEquals(image.readText(), File(pin.path).readText())
    }

    @Test
    fun recoveryRequiresAStableSourceDestinationAndSession() {
        val original = store()
        val image = source("image-source")
        val pin = original.add(1.0, 2.0, image.path)
        val target = "file:///new.dwg"
        val destination = store(drawing = target)
        assertTrue(runCatching { original.copyForRecovery(target) { error("Logout") } }.isFailure)
        assertTrue(destination.list().isEmpty())
        assertTrue(runCatching {
            original.copyForRecovery(target) { publish ->
                original.replace(pin.id, image.path)
                publish()
            }
        }.isFailure)
        assertTrue(destination.list().isEmpty())
        assertTrue(runCatching {
            original.copyForRecovery(target) { publish ->
                destination.add(15.0, 6.0, source("image-other").path)
                publish()
            }
        }.isFailure)
        assertEquals("image-other", File(destination.list().single().path).readText())
        assertFalse(temporary.root.walk().any { it.name.startsWith("recovery-") })
    }

    @Test
    fun aMissingSourceImageCannotPublishAPartialPhotoSet() {
        val photos = store()
        val first = photos.add(1.0, 2.0, source("image-1").path)
        val second = photos.add(3.0, 4.0, source("image-2").path)
        assertTrue(File(second.path).delete())
        val target = "file:///new.dwg"
        assertTrue(runCatching { photos.copyForRecovery(target) { it() } }.isFailure)
        assertTrue(store(drawing = target).list().isEmpty())
        assertEquals("image-1", File(first.path).readText())
        assertFalse(temporary.root.walk().any { it.name.startsWith("recovery-") })
    }

    @Test
    fun copySurvivesReopeningAndIsIsolatedByAccountAndDrawing() {
        val original = source("image-first")
        val pin = store().add(-1_000_000.125, 4_500_001.75, original.path)
        assertTrue(File(pin.path).isAbsolute)
        assertNotEquals(original.absolutePath, pin.path)
        original.writeText("changed externally")
        assertEquals("image-first", File(pin.path).readText())
        assertEquals(listOf(pin), store().list())
        assertTrue(store(account = "another").list().isEmpty())
        assertTrue(store(drawing = "content://drawings/other").list().isEmpty())
        assertTrue(store(drawing = "").list().isEmpty())
    }

    @Test
    fun replaceKeepsIdentityAndCoordinatesButChangesThePrivatePath() {
        val first = source("image-original")
        val second = source("image-edited")
        val pin = store().add(1.25, -2.5, first.path)
        val sibling = store().add(0.0, 0.0, first.path)
        val replacement = store().replace(pin.id, second.path)
        assertNotEquals(pin.path, replacement.path)
        assertEquals(pin.copy(path = replacement.path), replacement)
        assertEquals("image-edited", File(replacement.path).readText())
        assertFalse(File(pin.path).exists())
        assertEquals(listOf(replacement, sibling), store().list())
        store().remove(pin.id)
        store().remove(pin.id)
        assertEquals(listOf(sibling), store().list())
        assertFalse(File(replacement.path).exists())
        assertTrue(File(sibling.path).isFile)
        assertEquals("image-original", first.readText())
        assertEquals("image-edited", second.readText())
    }

    @Test
    fun failedProviderInvalidImageAndUnknownPinLeaveNoPartialFiles() {
        val original = source("image-original")
        val pin = store().add(3.0, 4.0, original.path)
        val folder = requireNotNull(File(pin.path).parentFile)
        val before = folder.listFiles()!!.associate { it.name to it.readText() }
        val failing = store(open = { throw IOException("provider unavailable") })
        assertThrows(IOException::class.java) { failing.replace(pin.id, "content://unavailable") }
        for (bad in listOf("", "invalid")) {
            assertThrows(IllegalArgumentException::class.java) {
                store().replace(pin.id, source(bad).path)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { store().replace("missing", original.path) }
        assertEquals(before, folder.listFiles()!!.associate { it.name to it.readText() })
        assertEquals(listOf(pin), store().list())
    }

    @Test
    fun removalDuringProviderReadCannotResurrectTheDeletedPhoto() {
        val source = source("image-original")
        val pin = store().add(1.0, 2.0, source.path)
        val editor = store(open = {
            store().remove(pin.id)
            source.inputStream()
        })
        assertThrows(IllegalArgumentException::class.java) { editor.replace(pin.id, source.path) }
        assertTrue(store().list().isEmpty())
        assertTrue(source.exists())
        assertFalse(temporary.root.walkTopDown().any { it.extension == "img" })
    }

    @Test
    fun corruptIndexCannotDeleteAnExternalPathOrBeOverwritten() {
        val original = source("image-original")
        val pin = store().add(1.0, 2.0, original.path)
        val index = File(File(pin.path).parentFile, "pins.json")
        val corrupted = JSONArray(index.readText())
        corrupted.getJSONObject(0).put("file", original.absolutePath)
        index.writeText(corrupted.toString())
        assertThrows(IllegalArgumentException::class.java) { store().remove(pin.id) }
        assertThrows(IllegalArgumentException::class.java) { store().add(5.0, 6.0, original.path) }
        assertEquals(corrupted.toString(), index.readText())
        assertTrue(File(pin.path).isFile)
        assertTrue(original.isFile)
    }

    @Test
    fun invalidCoordinatesAndOversizedImagesAreRejectedBeforeDecoding() {
        assertThrows(IllegalArgumentException::class.java) { store().add(Double.NaN, 1.0, "") }
        assertThrows(IllegalArgumentException::class.java) { store().add(1.0, Double.POSITIVE_INFINITY, "") }
        assertThrows(IllegalArgumentException::class.java) { store().add(1.0, 2.0, "", Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { drawingPhotoSampleSize(0, 100) }
        assertThrows(IllegalArgumentException::class.java) { drawingPhotoSampleSize(Int.MAX_VALUE, 1) }
        assertThrows(IllegalArgumentException::class.java) { drawingPhotoSampleSize(20_000, 20_000) }
        assertEquals(1, drawingPhotoSampleSize(512, 32))
        assertEquals(2, drawingPhotoSampleSize(513, 128))
        assertEquals(8, drawingPhotoSampleSize(4000, 3000))
    }

    @Test
    fun editsDuringUploadRetainDirectionAndNeedAnotherUpload() {
        val original = store().add(1.0, 2.0, source("image-original").path, 275.25)
        val edited = store().replace(original.id, source("image-edited").path)
        assertTrue(store().markSynced(original, "r1", "file-1"))
        val pending = store().pending().single()
        assertEquals(edited.copy(revision = "r1", remoteFile = "file-1"), pending)
        assertEquals(275.25, pending.angle!!, 0.0)
        assertFalse(store().markSynced(original, "stale", "wrong"))
        assertTrue(store().markSynced(pending, "r2", "file-2"))
        assertTrue(store().pending().isEmpty())
        val next = store().replace(original.id, source("image-new").path)
        assertTrue(next.dirty)
        assertEquals("r2", next.revision)
        assertEquals("file-2", next.remoteFile)
        assertEquals(original.angle, next.angle)
    }

    @Test
    fun deletingDuringFirstUploadSurvivesReopeningUntilExplicitDeleteReceipt() {
        val original = store().add(1.0, 2.0, source("image-original").path, 90.0)
        store().remove(original.id)
        val firstDelete = store().pending().single()
        assertTrue(store().list().isEmpty())
        assertTrue(firstDelete.deleted)
        assertEquals("", firstDelete.path)
        assertEquals("", firstDelete.revision)
        assertTrue(store().markSynced(original, "r1", "cloud"))
        val acknowledgedUpload = store().pending().single()
        assertEquals(firstDelete.copy(revision = "r1", remoteFile = "cloud"), acknowledgedUpload)
        assertFalse(store().markSynced(firstDelete, "", ""))
        assertTrue(store().markSynced(acknowledgedUpload, "r2", "cloud"))
        assertTrue(store().all().isEmpty())
        assertFalse(store().hasPending())
    }

    @Test
    fun remoteCopiesAndDeletesAreConditionalAndNeverConsumeInputFiles() {
        val download = source("image-remote")
        assertTrue(store().applyRemote(null, "pin", 1.0, 2.0, null, "r1", "cloud", download))
        val first = store().list().single()
        assertFalse(first.dirty)
        assertNotEquals(download.absolutePath, first.path)
        assertFalse(store().applyRemote(null, "pin", 1.0, 2.0, null, "r1", "cloud", download))
        assertTrue(store().applyRemote(first, "pin", 3.0, 4.0, 5.0, "r2", "cloud", download))
        val latest = store().list().single()
        assertEquals(DrawingPhoto("pin", 3.0, 4.0, latest.path, 5.0, "r2", false, false, "cloud"), latest)
        assertFalse(File(first.path).exists())
        assertFalse(store().applyRemote(first, "pin", 0.0, 0.0, null, "r3", "cloud", null))
        assertTrue(store().applyRemote(latest, "pin", 0.0, 0.0, null, "r3", "cloud", null))
        assertTrue(store().all().isEmpty())
        assertFalse(File(latest.path).exists())
        assertTrue(download.isFile)
    }

    @Test
    fun editWhileDownloadingWinsOverRemoteUpdateOrDeletion() {
        val download = source("image-remote")
        val edit = source("image-local")
        store().applyRemote(null, "pin", 1.0, 2.0, 90.0, "r1", "cloud", download)
        val before = store().list().single()
        val downloading = store(validated = { store().replace("pin", edit.path) })
        assertFalse(downloading.applyRemote(before, "pin", 0.0, 0.0, null, "r2", "cloud", download))
        val pending = store().pending().single()
        assertEquals("image-local", File(pending.path).readText())
        assertFalse(store().applyRemote(pending, "pin", 0.0, 0.0, null, "r2", "cloud", null))
        assertEquals(listOf(pending), store().all())
        assertEquals(1, temporary.root.walkTopDown().count { it.extension == "img" })
    }
}
