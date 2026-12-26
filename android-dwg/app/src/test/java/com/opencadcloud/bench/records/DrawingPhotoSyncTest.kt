package com.opencadcloud.bench

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DrawingPhotoSyncTest {
    @get:Rule val temporary = TemporaryFolder()

    private val projectId = "personal"
    private val fileId = "a".repeat(32)
    private val cloud = PhotoServer()

    private inner class Device(name: String) {
        private val root = temporary.newFolder(name)
        private val cache = root.resolve("cache").apply { mkdir() }
        private val uri = "content://drawings/" + name

        // Reopen the on-disk store each time, as a background sync would after a restart.
        val store: DrawingPhotoStore
            get() = DrawingPhotoStore(
                root, "account", uri,
                openSource = { File(it).inputStream() },
                validateImage = { require(it.length() > 0) },
            )

        fun sync(allowed: () -> Boolean = { true }): Boolean =
            syncDrawingPhotos(store, cloud, projectId, fileId, cache, allowed)
    }

    /** Simulate generation checks and tombstones without sharing paths across devices. */
    private inner class PhotoServer : PhotoTransport {
        private val rows = mutableMapOf<String, RemotePhoto>()
        private val originals = mutableMapOf<String, ByteArray>()
        var manifests = 0
        var downloads = 0
        var publications = 0
        var afterManifest: () -> Unit = {}

        private fun checkTarget(project: String, file: String) {
            assertEquals(projectId, project)
            assertEquals(fileId, file)
        }

        override fun manifest(project: String, file: String): List<RemotePhoto> {
            checkTarget(project, file)
            manifests++
            afterManifest()
            return rows.values.toList()
        }

        override fun publish(
            project: String,
            file: String,
            photo: DrawingPhoto,
            allowed: () -> Boolean,
        ): String {
            checkTarget(project, file)
            assertTrue(allowed())
            if (photo.revision != rows[photo.id]?.revision.orEmpty()) {
                throw GatewayFailure(409, "Revision changed")
            }
            val bytes = if (photo.deleted) byteArrayOf() else File(photo.path).readBytes()
            if (photo.deleted) originals.remove(photo.id) else originals[photo.id] = bytes
            val digest = if (photo.deleted) "" else MessageDigest.getInstance("SHA-256").digest(bytes).digestHex()
            publications++
            val revision = publications.toString(16).padStart(64, '0')
            rows[photo.id] = RemotePhoto(
                photo.id, photo.x, photo.y, photo.angle, revision, photo.deleted, digest, bytes.size.toLong(),
            )
            return revision
        }

        override fun download(
            project: String,
            file: String,
            photo: RemotePhoto,
            target: File,
            allowed: () -> Boolean,
        ) {
            checkTarget(project, file)
            assertTrue(allowed())
            assertFalse(photo.deleted)
            assertEquals(rows[photo.id], photo)
            downloads++
            target.writeBytes(originals.getValue(photo.id))
        }
    }

    @Test
    fun roundTripAcrossTwoDevicesTransfersOnlyChangedPhotosAndPropagatesDeletion() {
        val first = Device("first")
        val second = Device("second")
        val original = temporary.newFile().apply { writeBytes(byteArrayOf(-1, 0, 7, 27)) }
        val edited = temporary.newFile().apply { writeBytes(byteArrayOf(5, 0, -2, 29, 0)) }
        val pin = first.store.add(128.75, -214.5, original.path, angle = 315.25)

        assertTrue(first.sync())
        assertFalse(first.store.hasPending())
        assertEquals(1, cloud.publications)
        assertEquals(0, cloud.downloads)
        assertTrue(second.sync())
        val received = second.store.list().single()
        assertEquals(pin.id, received.id)
        assertEquals(pin.x, received.x, 0.0)
        assertEquals(pin.y, received.y, 0.0)
        assertEquals(pin.angle, received.angle)
        assertNotEquals(pin.path, received.path)
        assertArrayEquals(original.readBytes(), File(received.path).readBytes())
        assertTrue(second.sync())
        assertEquals(1, cloud.downloads)
        assertEquals(1, cloud.publications)

        second.store.replace(received.id, edited.path)
        assertTrue(second.sync())
        assertTrue(first.sync())
        val updated = first.store.list().single()
        assertEquals(pin.id, updated.id)
        assertEquals(pin.angle, updated.angle)
        assertNotEquals(received.revision, updated.revision)
        assertArrayEquals(edited.readBytes(), File(updated.path).readBytes())
        assertEquals(2, cloud.downloads)
        assertEquals(2, cloud.publications)

        first.store.remove(pin.id)
        assertTrue(first.sync())
        assertFalse(first.store.hasPending())
        assertTrue(second.sync())
        assertTrue(first.store.list().isEmpty())
        assertTrue(second.store.list().isEmpty())
        assertFalse(second.store.hasPending())
        assertEquals(3, cloud.publications)
        assertEquals(2, cloud.downloads)
        assertTrue(original.isFile && edited.isFile)
    }

    @Test
    fun cancelledBeforeUploadLeavesThePinPendingForRetry() {
        val device = Device("offline")
        val input = temporary.newFile().apply { writeText("original") }
        val pin = device.store.add(0.0, 0.0, input.path)
        assertFalse(device.sync { false })
        assertEquals(0, cloud.manifests)
        assertEquals(0, cloud.publications)
        assertEquals(listOf(pin), device.store.pending())
        assertEquals("original", File(pin.path).readText())
        assertTrue(device.sync())
        assertFalse(device.store.hasPending())
        assertEquals(1, cloud.publications)
    }

    @Test
    fun policyChangeAfterManifestPreventsDownloadUntilRetry() {
        val first = Device("source")
        val second = Device("receiver")
        val input = temporary.newFile().apply { writeText("original") }
        val pin = first.store.add(3.0, 4.0, input.path)
        assertTrue(first.sync())
        var allowed = true
        cloud.afterManifest = { allowed = false }
        assertFalse(second.sync { allowed })
        assertTrue(second.store.all().isEmpty())
        assertEquals(0, cloud.downloads)
        cloud.afterManifest = {}
        assertTrue(second.sync())
        assertEquals(pin.id, second.store.list().single().id)
        assertEquals(1, cloud.downloads)
    }
}
