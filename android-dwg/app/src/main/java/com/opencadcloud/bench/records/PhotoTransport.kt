package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.json.JSONObject

internal data class RemotePhoto(
    val id: String,
    val x: Double,
    val y: Double,
    val angle: Double?,
    val revision: String,
    val deleted: Boolean,
    val sha256: String,
    val size: Long,
)

internal interface PhotoTransport {
    fun manifest(project: String, file: String): List<RemotePhoto>

    fun publish(project: String, file: String, photo: DrawingPhoto, allowed: () -> Boolean): String

    fun download(
        project: String,
        file: String,
        photo: RemotePhoto,
        target: File,
        allowed: () -> Boolean,
    )
}

/** GatewayClient retains ownership of cookies, workspace selection, CSRF and HTTP errors. */
internal class GatewayPhotoTransport(
    private val manifestText: (path: String, project: String) -> String,
    private val request: (path: String, project: String, upload: Boolean) -> HttpURLConnection,
    private val checkResponse: (HttpURLConnection) -> Unit,
) : PhotoTransport {
    override fun manifest(project: String, file: String): List<RemotePhoto> {
        val response = JSONObject(manifestText(collection(project, file), project))
        val photos = response.getJSONArray("photos")
        val ids = mutableSetOf<String>()
        return List(photos.length()) { index ->
            val row = photos.getJSONObject(index)
            val bytes = row.get("size")
            require(bytes is Int || bytes is Long)
            val photo = RemotePhoto(
                id = row.getString("id"),
                x = row.getDouble("x"),
                y = row.getDouble("y"),
                angle = if (row.isNull("angle")) null else row.getDouble("angle"),
                revision = row.getString("revision"),
                deleted = requireNotNull(row.get("deleted") as? Boolean),
                sha256 = row.getString("sha256"),
                size = row.getLong("size"),
            )
            validate(photo)
            require(ids.add(photo.id.lowercase()))
            photo
        }
    }

    override fun publish(
        project: String,
        file: String,
        photo: DrawingPhoto,
        allowed: () -> Boolean,
    ): String {
        checkTransfer(allowed)
        val path = collection(project, file) + "/" + photo.id
        require(photoId.matches(photo.id))
        require(photo.x.isFinite() && photo.y.isFinite() && photo.angle?.isFinite() != false)
        require(photo.revision.isEmpty() || hexDigest.matches(photo.revision))
        val source = if (photo.deleted) null else File(photo.path)
        val size = source?.length() ?: 0L
        if (source != null) require(source.isFile && size in 1..MAX_BYTES)
        val metadata = JSONObject()
            .put("x", photo.x)
            .put("y", photo.y)
            .put("angle", photo.angle ?: JSONObject.NULL)
            .put("base", photo.revision)
            .put("deleted", photo.deleted)
        val connection = request(path, project, true)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("X-Photo-Meta", metadata.toString())
            connection.setFixedLengthStreamingMode(size)
            checkTransfer(allowed)
            connection.outputStream.use { output ->
                source?.inputStream()?.use { input -> copyExact(input, output, size, allowed) }
            }
            checkResponse(connection)
            val reply = ByteArrayOutputStream()
            connection.inputStream.use { AttachmentCopy.copy(it, reply, 65_536L) }
            val revision = JSONObject(reply.toString("UTF-8")).getString("revision")
            require(hexDigest.matches(revision))
            return revision
        } finally {
            connection.disconnect()
        }
    }

    override fun download(
        project: String,
        file: String,
        photo: RemotePhoto,
        target: File,
        allowed: () -> Boolean,
    ) {
        checkTransfer(allowed)
        validate(photo)
        require(!photo.deleted)
        val path = collection(project, file) + "/" + photo.id + "?revision=" + photo.revision
        val connection = request(path, project, false)
        try {
            connection.setRequestProperty("Accept", "application/octet-stream")
            connection.setRequestProperty("Accept-Encoding", "identity")
            checkTransfer(allowed)
            checkResponse(connection)
            val length = connection.contentLengthLong
            require(length == -1L || length == photo.size)
            val stage = File.createTempFile(".photo-", ".part", target.absoluteFile.parentFile)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                connection.inputStream.use { input ->
                    stage.outputStream().use { output ->
                        copyExact(input, DigestOutputStream(output, digest), photo.size, allowed)
                        output.fd.sync()
                    }
                }
                require(digest.digest().digestHex().equals(photo.sha256, ignoreCase = true))
                checkTransfer(allowed)
                Files.move(
                    stage.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                stage.delete()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun collection(project: String, file: String): String {
        require(projectId.matches(project) && fileId.matches(file))
        return "/api/files/" + file + "/photos"
    }

    private fun validate(photo: RemotePhoto) {
        require(photoId.matches(photo.id) && hexDigest.matches(photo.revision))
        require(photo.x.isFinite() && photo.y.isFinite() && photo.angle?.isFinite() != false)
        if (photo.deleted) require(photo.size == 0L && photo.sha256.isEmpty())
        else require(photo.size in 1..MAX_BYTES && hexDigest.matches(photo.sha256))
    }

    private fun checkTransfer(allowed: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || !allowed()) {
            throw InterruptedIOException("Fotoğraf aktarımı durduruldu.")
        }
    }

    private fun copyExact(input: InputStream, output: OutputStream, size: Long, allowed: () -> Boolean) {
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0L) {
            checkTransfer(allowed)
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            require(count > 0)
            checkTransfer(allowed)
            output.write(buffer, 0, count)
            remaining -= count
        }
        require(input.read() == -1)
    }

    private companion object {
        const val MAX_BYTES = 32L * 1024 * 1024
        val projectId = Regex("(?:[a-f0-9]{32}:)?[A-Za-z0-9_-]+")
        val fileId = Regex("[a-f0-9]{32}")
        val photoId = Regex("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}")
        val hexDigest = Regex("[a-fA-F0-9]{64}")
    }
}
