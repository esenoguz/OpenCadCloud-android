package com.opencadcloud.bench

import java.io.File
import java.io.IOException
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
        var attempts = 0
        var publications = 0
        var afterManifest: () -> Unit = {}
        var afterCommit: () -> Unit = {}
        var manifestOverride: List<RemotePhoto>? = null
        fun head(id: String) = rows.getValue(id)

        private fun checkTarget(project: String, file: String) {
            assertEquals(projectId, project)
            assertEquals(fileId, file)
        }

        override fun manifest(project: String, file: String): List<RemotePhoto> {
            checkTarget(project, file)
            manifests++
            afterManifest()
            return manifestOverride ?: rows.values.toList()
        }

        override fun publish(
            project: String,
            file: String,
            photo: DrawingPhoto,
            allowed: () -> Boolean,
        ): String {
            checkTarget(project, file)
            assertTrue(allowed())
            attempts++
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
            afterCommit()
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

    private fun loseReply(device: Device) {
        cloud.afterCommit = { throw IOException("Response lost after server commit") }
        try {
            assertThrows(IOException::class.java) { device.sync() }
        } finally {
            cloud.afterCommit = {}
        }
        assertTrue(device.store.hasPending())
    }

    @Test
    fun lostCreateReplaceAndDeleteRepliesRecoverWithoutAnotherPost() {
        val device = Device("lost-replies")
        val original = temporary.newFile().apply { writeBytes(ByteArray(131_101) { it.toByte() }) }
        val replacement = temporary.newFile().apply { writeText("replacement") }
        val photo = device.store.add(9.5, -10.25, original.path, angle = 72.0)
        loseReply(device)
        assertTrue(device.sync())
        val first = device.store.list().single()
        assertEquals(cloud.head(photo.id).revision, first.revision)
        assertEquals("$projectId/$fileId", first.remoteFile)
        assertEquals(photo.path, first.path)
        assertFalse(first.dirty)

        device.store.replace(photo.id, replacement.path)
        loseReply(device)
        assertTrue(device.sync())
        assertNotEquals(first.revision, device.store.list().single().revision)
        assertEquals(cloud.head(photo.id).revision, device.store.list().single().revision)

        device.store.remove(photo.id)
        loseReply(device)
        val deleted = cloud.head(photo.id)
        for (incomplete in listOf(
            emptyList(), listOf(deleted.copy(revision = "")), listOf(deleted.copy(size = 1)),
            listOf(deleted.copy(sha256 = "a".repeat(64))), listOf(deleted.copy(angle = null)),
        )) {
            cloud.manifestOverride = incomplete
            assertFalse(device.sync())
            assertTrue(device.store.pending().single().deleted)
        }
        cloud.manifestOverride = null
        assertTrue(device.sync())
        assertTrue(device.store.all().isEmpty())
        assertEquals(3, cloud.attempts)
        assertEquals(3, cloud.publications)
        assertEquals(0, cloud.downloads)
    }

    @Test
    fun partialMetadataOrDifferentContentsNeverAcknowledgeOrOverwrite() {
        val device = Device("mismatch")
        val original = temporary.newFile().apply { writeText("ABCD") }
        val photo = device.store.add(10.25, -2.5, original.path, angle = 0.0)
        loseReply(device)
        val head = cloud.head(photo.id)
        for (invalid in listOf(
            head.copy(x = 10.250001), head.copy(y = 2.5),
            head.copy(angle = null), head.copy(angle = 360.0),
            head.copy(revision = ""), head.copy(revision = "x".repeat(64)),
            head.copy(sha256 = ""), head.copy(sha256 = "a".repeat(64)),
            head.copy(size = head.size + 1), head.copy(size = 0),
            head.copy(deleted = true, size = 0, sha256 = ""),
        )) {
            cloud.manifestOverride = listOf(invalid)
            assertFalse(device.sync())
            assertEquals(photo, device.store.pending().single())
        }
        cloud.manifestOverride = null
        val source = File(photo.path)
        source.writeText("WXYZ")
        assertFalse(device.sync())
        assertTrue(source.delete())
        assertFalse(device.sync())
        assertEquals(photo, device.store.pending().single())
        assertEquals(1, cloud.attempts)
        assertEquals(0, cloud.downloads)
    }

    @Test
    fun anotherIdOrDrawingCannotSupplyAReceiptForTheSameBytes() {
        val device = Device("identity")
        val input = temporary.newFile().apply { writeText("same") }
        val photo = device.store.add(1.0, 2.0, input.path)
        val other = device.store.add(1.0, 2.0, input.path)
        assertTrue(device.sync())
        val pending = device.store.replace(photo.id, input.path)
        loseReply(device)
        cloud.manifestOverride = listOf(cloud.head(other.id))
        assertFalse(device.sync())
        assertEquals(pending, device.store.pending().single())
        cloud.manifestOverride = null
        assertTrue(device.sync())

        for (key in listOf("other/$fileId", "$projectId/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")) {
            val moved = Device("moved-" + key.substringBefore('/'))
            val pin = moved.store.add(1.0, 2.0, input.path)
            assertTrue(moved.store.markSynced(pin, "a".repeat(64), key))
            val replacement = moved.store.replace(pin.id, input.path)
            cloud.manifestOverride = listOf(cloud.head(photo.id).copy(id = pin.id))
            assertFalse(moved.sync())
            assertEquals(replacement, moved.store.pending().single())
        }
        assertEquals(3, cloud.attempts)
        assertEquals(0, cloud.downloads)
    }

    @Test
    fun sessionChangesDuringPublicationAndRecoveryLeaveTheReceiptPending() {
        val device = Device("session")
        val input = temporary.newFile().apply { writeText("private") }
        val photo = device.store.add(1.0, 2.0, input.path)
        var generation = 1
        cloud.afterCommit = { generation++ }
        assertFalse(device.sync { generation == 1 })
        assertEquals(photo, device.store.pending().single())
        cloud.afterManifest = { generation++ }
        assertFalse(device.sync { generation == 2 })
        assertEquals(photo, device.store.pending().single())
        cloud.afterManifest = {}
        assertTrue(device.sync { generation == 3 })
        assertEquals(1, cloud.attempts)
    }

    @Test
    fun uncertainCommitDoesNotClearALaterEditOrRemoval() {
        for (remove in listOf(false, true)) {
            val device = Device("concurrent-$remove")
            val input = temporary.newFile().apply { writeText("first") }
            val edit = temporary.newFile().apply { writeText("other") }
            val photo = device.store.add(1.0, 2.0, input.path)
            cloud.afterCommit = {
                if (remove) device.store.remove(photo.id)
                else device.store.replace(photo.id, edit.path)
                throw IOException("Reply lost")
            }
            assertThrows(IOException::class.java) { device.sync() }
            cloud.afterCommit = {}
            val pending = device.store.pending().single()
            assertFalse(device.sync())
            assertEquals(pending, device.store.pending().single())
            assertEquals(remove, pending.deleted)
            if (!remove) assertEquals("other", File(pending.path).readText())
            assertEquals("", pending.revision)
        }
        assertEquals(2, cloud.attempts)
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
