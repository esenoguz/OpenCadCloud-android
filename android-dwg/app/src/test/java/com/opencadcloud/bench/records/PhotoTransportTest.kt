package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhotoTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    private val file = "f".repeat(32)
    private val id = "6522cf4c-d08a-4c1a-83f0-a17fab82db73"
    private val generation = "b".repeat(64)
    private val image = byteArrayOf(0, -1, 12, 20, 0)
    private val sha = MessageDigest.getInstance("SHA-256").digest(image).digestHex()
    private val remote = RemotePhoto(id, 1.25, -4.0, null, generation, false, sha, image.size.toLong())
    private val requests = mutableListOf<Response>()
    private var response = image
    private var status = 200
    private var length = -1L

    private inner class Response(url: URL) : HttpURLConnection(url) {
        val body = ByteArrayOutputStream()
        var closed = false
        var announced = -1L

        override fun connect() {}
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentLengthLong() = length
        override fun setFixedLengthStreamingMode(size: Long) { announced = size }
        override fun getOutputStream() = body
        override fun getInputStream() =
            if (url.path == "/api/cloud/projects/switch") {
                """{"csrf":"workspace-token"}""".byteInputStream()
            } else response.inputStream()
        override fun getErrorStream() = """{"error":"conflict"}""".byteInputStream()
    }

    private val transport = GatewayClient("https://test.invalid") { url ->
        Response(url).also { requests.add(it) }
    }.apply {
        val snapshot = JSONObject()
            .put("account", "tester")
            .put("displayName", "Tester")
            .put("base", "https://test.invalid")
            .put("expires", System.currentTimeMillis() + 600_000L)
            .put("csrf", "primary-token")
            .put("cookies", JSONArray())
        restoreSession(snapshot.toString(), offline = true)
    }.photoTransport()

    private fun metadata() = JSONObject()
        .put("id", id)
        .put("x", remote.x)
        .put("y", remote.y)
        .put("angle", JSONObject.NULL)
        .put("revision", generation)
        .put("deleted", false)
        .put("sha256", sha)
        .put("size", remote.size)

    private fun manifest(vararg rows: JSONObject) {
        val photos = JSONArray()
        rows.forEach { photos.put(it) }
        response = JSONObject().put("photos", photos).toString().toByteArray()
    }

    @Test
    fun manifestUsesProjectAndPreservesNullAnglesAndTombstones() {
        val deleted = metadata().put("id", id.replaceFirst('6', '7'))
            .put("deleted", true).put("angle", 123.5).put("sha256", "").put("size", 0)
        manifest(metadata(), deleted)
        val rows = transport.manifest("personal", file)
        assertEquals(remote, rows.first())
        assertTrue(rows.last().deleted)
        assertEquals(123.5, rows.last().angle!!, 0.0)
        val connection = requests.single()
        assertEquals("/api/files/" + file + "/photos", connection.url.path)
        assertEquals("personal", connection.getRequestProperty("X-OpenCadCloud-Project"))
        assertEquals("GET", connection.requestMethod)
        assertTrue(connection.closed)
    }

    @Test
    fun rejectsMalformedProjectFileIdsAndManifestEntries() {
        assertThrows(IllegalArgumentException::class.java) { transport.manifest("", file) }
        assertThrows(IllegalArgumentException::class.java) { transport.manifest("main", "../other") }
        assertThrows(IllegalArgumentException::class.java) { transport.manifest("main", file.uppercase()) }
        assertTrue(requests.isEmpty())
        for (bad in listOf(
            metadata().put("id", "../other"),
            metadata().put("revision", "wrong"),
            metadata().put("sha256", ""),
            metadata().put("size", 32L * 1024 * 1024 + 1),
            metadata().put("deleted", true),
        )) {
            manifest(bad)
            assertThrows(IllegalArgumentException::class.java) { transport.manifest("main", file) }
        }
        manifest(metadata(), metadata())
        assertThrows(IllegalArgumentException::class.java) { transport.manifest("main", file) }
    }

    @Test
    fun publishUsesWorkspaceTokenAndDeleteHasNoBody() {
        val source = temporary.newFile().apply { writeBytes(image) }
        val local = DrawingPhoto(id, 1.25, -4.0, source.path, angle = 45.5)
        val workspace = "1".repeat(32)
        val project = workspace + ":personal"
        response = JSONObject().put("revision", generation).toString().toByteArray()
        assertEquals(generation, transport.publish(project, file, local) { true })
        assertEquals(2, requests.size)
        assertEquals("primary-token", requests.first().getRequestProperty("X-CSRF-Token"))
        val sent = requests.last()
        assertEquals("POST", sent.requestMethod)
        assertEquals("/api/files/" + file + "/photos/" + id, sent.url.path)
        assertEquals("application/octet-stream", sent.getRequestProperty("Content-Type"))
        assertEquals("workspace-token", sent.getRequestProperty("X-CSRF-Token"))
        assertEquals("personal", sent.getRequestProperty("X-OpenCadCloud-Project"))
        assertEquals(workspace, sent.getRequestProperty("X-OpenCadCloud-Workspace"))
        assertEquals(image.size.toLong(), sent.announced)
        assertArrayEquals(image, sent.body.toByteArray())
        val meta = JSONObject(sent.getRequestProperty("X-Photo-Meta"))
        assertEquals("", meta.getString("base"))
        assertEquals(45.5, meta.getDouble("angle"), 0.0)
        assertFalse(meta.getBoolean("deleted"))
        val deleted = local.copy(deleted = true, path = "", revision = generation, angle = null)
        transport.publish(project, file, deleted) { true }
        val deletion = requests.last()
        assertEquals(0L, deletion.announced)
        assertEquals(0, deletion.body.size())
        val deletionMeta = JSONObject(deletion.getRequestProperty("X-Photo-Meta"))
        assertTrue(deletionMeta.getBoolean("deleted"))
        assertTrue(deletionMeta.has("angle") && deletionMeta.isNull("angle"))
        assertEquals(generation, deletionMeta.getString("base"))
        assertTrue(requests.all { it.closed })
    }

    @Test
    fun downloadVerifiesBytesBeforeReplacingTarget() {
        val target = temporary.newFile()
        target.writeText("previous")
        for (bad in listOf(image.dropLast(1).toByteArray(), image + 1.toByte(), ByteArray(image.size))) {
            response = bad
            assertThrows(IllegalArgumentException::class.java) {
                transport.download("main", file, remote, target) { true }
            }
            assertEquals("previous", target.readText())
        }
        response = image
        length = image.size + 1L
        assertThrows(IllegalArgumentException::class.java) {
            transport.download("main", file, remote, target) { true }
        }
        assertEquals("previous", target.readText())
        length = remote.size
        transport.download("main", file, remote, target) { true }
        assertArrayEquals(image, target.readBytes())
        val connection = requests.last()
        assertEquals("revision=" + generation, connection.url.query)
        assertEquals("identity", connection.getRequestProperty("Accept-Encoding"))
        assertEquals("main", connection.getRequestProperty("X-OpenCadCloud-Project"))
        assertTrue(requests.all { it.closed })
        assertEquals(listOf(target), temporary.root.listFiles()!!.toList())
    }

    @Test
    fun policyRevocationAndOversizedUploadsDoNotPublishFiles() {
        val target = temporary.newFile().apply { writeText("previous") }
        val local = DrawingPhoto(id, 0.0, 1.0, target.path)
        assertThrows(InterruptedIOException::class.java) { transport.publish("main", file, local) { false } }
        assertTrue(requests.isEmpty())
        var checks = 0
        assertThrows(InterruptedIOException::class.java) {
            transport.download("main", file, remote, target) { ++checks < 4 }
        }
        assertEquals("previous", target.readText())
        assertEquals(listOf(target), temporary.root.listFiles()!!.toList())
        RandomAccessFile(target, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        assertThrows(IllegalArgumentException::class.java) { transport.publish("main", file, local) { true } }
        assertTrue(requests.single().closed)
    }

    @Test
    fun serverConflictAndInvalidReceiptCannotBeMistakenForSuccess() {
        val local = DrawingPhoto(id, 0.0, 1.0, "", deleted = true)
        status = 409
        val error = assertThrows(GatewayFailure::class.java) { transport.publish("main", file, local) { true } }
        assertEquals(409, error.status)
        status = 200
        response = """{"revision":"not-a-generation"}""".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { transport.publish("main", file, local) { true } }
        assertTrue(requests.all { it.closed })
    }
}
