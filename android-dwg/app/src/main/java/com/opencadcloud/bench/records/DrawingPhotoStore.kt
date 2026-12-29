package com.opencadcloud.bench

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** World coordinates, optional direction in degrees and the last acknowledged cloud generation. */
internal data class DrawingPhoto(
    val id: String,
    val x: Double,
    val y: Double,
    val path: String,
    val angle: Double? = null,
    val revision: String = "",
    val dirty: Boolean = true,
    val deleted: Boolean = false,
    val remoteFile: String = "",
)

// Offline pins belong to the library file. Account sync links use the exact granted URI.
internal fun Context.photoDrawingKey(account: String, uri: String): String =
    if (account.isEmpty()) drawingStorageKey(Uri.parse(uri)) else uri

/** Blocking operations. Multiple screens may access the same drawing concurrently. */
internal class DrawingPhotoStore(
    root: File,
    account: String,
    private val drawingUri: String,
    private val openSource: (String) -> InputStream,
    private val validateImage: (File) -> Unit,
) {
    constructor(context: Context, account: String, drawingUri: String) : this(
        context.noBackupFilesDir,
        account,
        context.photoDrawingKey(account, drawingUri),
        openSource = { value ->
            val uri = if (value.startsWith("/")) Uri.fromFile(File(value)) else Uri.parse(value)
            require(uri.scheme == "content" || uri.scheme == "file")
            requireNotNull(context.contentResolver.openInputStream(uri))
        },
        validateImage = ::checkDrawingPhoto,
    )

    private val directory =
        File(root, "drawing-photos").resolve(key(account)).resolve(key(drawingUri)).absoluteFile
    private val index = File(directory, "pins.json")

    fun list(): List<DrawingPhoto> = all().filterNot { it.deleted }

    fun all(): List<DrawingPhoto> = synchronized(indexLock) { readIndex() }

    /** A verified save redirected this exact document to a fresh local URI.
     * New IDs are local to the copy. Never inherit a server binding or replay a deletion.
     */
    fun copyForRecovery(targetUri: String, publishIfCurrent: (() -> Unit) -> Unit) {
        require(drawingUri.isNotBlank() && targetUri.isNotBlank() && targetUri != drawingUri)
        val snapshot = list()
        if (snapshot.isEmpty()) return
        val target = File(directory.parentFile, key(targetUri))
        check(!target.exists())
        val stage = Files.createTempDirectory(directory.parentFile!!.toPath(), "recovery-").toFile()
        var published = false
        try {
            val copied = snapshot.map { pin ->
                val source = File(pin.path)
                check(Files.isRegularFile(source.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                val image = File.createTempFile("photo-", ".img", stage)
                val digest = MessageDigest.getInstance("SHA-256")
                java.security.DigestInputStream(source.inputStream(), digest).use { input ->
                    image.outputStream().use { output ->
                        check(AttachmentCopy.copy(input, output) > 0)
                        output.fd.sync()
                    }
                }
                check(CadTextGlyphs.sha256(image) == digest.digest().digestHex())
                validateImage(image)
                DrawingPhoto(UUID.randomUUID().toString(), pin.x, pin.y, image.absolutePath, pin.angle)
            }
            // The index stores relative basenames. Prepare it before taking either lock.
            writeIndex(copied, stage)
            publishIfCurrent {
                synchronized(indexLock) {
                    check(!published && list() == snapshot && !target.exists())
                    Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    published = true
                }
            }
            check(published)
        } finally {
            if (!published) stage.deleteRecursively()
        }
    }

    fun pending(): List<DrawingPhoto> = all().filter { it.dirty }

    fun hasPending(): Boolean = all().any { it.dirty }

    fun add(x: Double, y: Double, uri: String, angle: Double? = null,
            publication: PhotoPublication? = null): DrawingPhoto {
        require(x.isFinite() && y.isFinite() && angle?.isFinite() != false)
        return publishLocal(uri, publication) { copy, pins ->
            val photo = DrawingPhoto(UUID.randomUUID().toString(), x, y, copy.absolutePath, angle)
            pins.add(photo)
            photo
        }
    }

    fun replace(id: String, uri: String): DrawingPhoto =
        publishLocal(uri) { copy, pins ->
            val position = pins.indexOfFirst { it.id == id && !it.deleted }
            require(position >= 0)
            val edited = pins[position].copy(path = copy.absolutePath, dirty = true)
            pins[position] = edited
            edited
        }

    fun remove(id: String) {
        synchronized(indexLock) {
            val pins = readIndex().toMutableList()
            val position = pins.indexOfFirst { it.id == id && !it.deleted }
            if (position < 0) return
            val old = pins[position]
            // Even a new photo may have an upload in flight. Keep its delete intent.
            pins[position] = old.copy(path = "", dirty = true, deleted = true)
            writeIndex(pins)
            File(old.path).delete()
        }
    }

    /** A newer local edit needs the upload's new base generation, but remains pending. */
    fun markSynced(expected: DrawingPhoto, revision: String, remoteFile: String): Boolean {
        require(expected.deleted || revision.isNotBlank())
        synchronized(indexLock) {
            val pins = readIndex().toMutableList()
            val position = pins.indexOfFirst { it.id == expected.id }
            if (position < 0) return false
            val current = pins[position]
            if (!expected.dirty || !current.dirty || current.revision != expected.revision ||
                current.remoteFile != expected.remoteFile
            ) return false
            if (current == expected && current.deleted) {
                pins.removeAt(position)
            } else {
                pins[position] = current.copy(
                    revision = revision,
                    remoteFile = remoteFile,
                    dirty = current != expected,
                )
            }
            writeIndex(pins)
            return true
        }
    }

    /** A null file denotes a remote deletion. Never overwrite an edit made during a download. */
    fun applyRemote(
        expected: DrawingPhoto?,
        id: String,
        x: Double,
        y: Double,
        angle: Double?,
        revision: String,
        remoteFile: String,
        file: File?,
    ): Boolean {
        require(id.isNotBlank() && drawingUri.isNotBlank())
        if (expected != null && (expected.id != id || expected.dirty)) return false
        synchronized(indexLock) {
            val pins = readIndex()
            val current = pins.firstOrNull { it.id == id }
            if (current != expected) return false
            if (file == null) {
                if (current != null) {
                    writeIndex(pins - current)
                    if (!current.deleted) File(current.path).delete()
                }
                return true
            }
        }
        require(x.isFinite() && y.isFinite() && angle?.isFinite() != false && revision.isNotBlank())
        val source = requireNotNull(file)
        return publishCopy({ source.inputStream() }) { copy, pins ->
            val position = pins.indexOfFirst { it.id == id }
            if (pins.getOrNull(position) != expected) return@publishCopy null
            val photo = DrawingPhoto(
                id, x, y, copy.absolutePath, angle, revision, dirty = false, remoteFile = remoteFile,
            )
            if (position < 0) pins.add(photo) else pins[position] = photo
            photo
        } != null
    }

    private fun publishLocal(
        uri: String,
        publication: PhotoPublication? = null,
        update: (File, MutableList<DrawingPhoto>) -> DrawingPhoto,
    ) = checkNotNull(publishCopy({ openSource(uri) }, publication, update))

    // Do not hold the index lock while a provider streams or decodes a photo. A fresh
    // copy is invisible until the atomic index rename and also invalidates UI caches.
    private fun publishCopy(
        open: () -> InputStream,
        publication: PhotoPublication? = null,
        update: (File, MutableList<DrawingPhoto>) -> DrawingPhoto?,
    ): DrawingPhoto? {
        require(drawingUri.isNotBlank())
        check(directory.mkdirs() || directory.isDirectory)
        val copy = File.createTempFile("photo-", ".img", directory)
        var published = false
        try {
            open().use { source ->
                copy.outputStream().use { output ->
                    require(AttachmentCopy.copy(source, output) > 0)
                    output.fd.sync()
                }
            }
            validateImage(copy)
            return synchronized(indexLock) {
                val current = readIndex()
                val pins = current.toMutableList()
                val changed = update(copy, pins) ?: return@synchronized null
                writeIndex(pins, publication = publication)
                published = true
                current.firstOrNull { it.id == changed.id && !it.deleted }?.let { File(it.path).delete() }
                changed
            }
        } finally {
            if (!published) copy.delete()
        }
    }

    private fun readIndex(): List<DrawingPhoto> {
        if (drawingUri.isBlank() || !index.exists()) return emptyList()
        val data = JSONArray(index.readText())
        val ids = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        return List(data.length()) { i ->
            val row = data.getJSONObject(i)
            val id = row.getString("id")
            require(id.isNotBlank() && ids.add(id))
            val deleted = row.getBoolean("deleted")
            val file = row.getString("file")
            // Never trust an absolute path or traverse out of this account and drawing.
            if (deleted) require(file.isEmpty()) else require(privateName.matches(file) && names.add(file))
            val x = row.getDouble("x")
            val y = row.getDouble("y")
            val angle = if (row.isNull("angle")) null else row.getDouble("angle")
            require(x.isFinite() && y.isFinite() && angle?.isFinite() != false)
            DrawingPhoto(
                id, x, y, if (deleted) "" else File(directory, file).absolutePath,
                angle = angle,
                revision = row.getString("revision"),
                dirty = row.getBoolean("dirty"),
                deleted = deleted,
                remoteFile = row.getString("remoteFile"),
            )
        }
    }

    private fun writeIndex(pins: List<DrawingPhoto>, folder: File = directory, publication: PhotoPublication? = null) {
        val data = JSONArray()
        for (pin in pins) {
            data.put(
                JSONObject()
                    .put("id", pin.id)
                    .put("x", pin.x)
                    .put("y", pin.y)
                    .put("file", if (pin.deleted) "" else File(pin.path).name)
                    .put("angle", pin.angle)
                    .put("revision", pin.revision)
                    .put("dirty", pin.dirty)
                    .put("deleted", pin.deleted)
                    .put("remoteFile", pin.remoteFile)
            )
        }
        val temporary = File.createTempFile("pins-", ".tmp", folder)
        try {
            temporary.outputStream().use { output ->
                output.write(data.toString().toByteArray())
                output.fd.sync()
            }
            fun commit() {
                Files.move(
                    temporary.toPath(),
                    File(folder, "pins.json").toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            if (publication == null) commit() else publication.commit(::commit)
        } finally {
            temporary.delete()
        }
    }

    private companion object {
        val indexLock = Any()
        val privateName = Regex("""photo-[a-zA-Z0-9_-]+\.img""")

        fun key(text: String) =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).digestHex()
    }
}

private fun checkDrawingPhoto(file: File) {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    options.inSampleSize = drawingPhotoSampleSize(options.outWidth, options.outHeight)
    options.inJustDecodeBounds = false
    requireNotNull(BitmapFactory.decodeFile(file.absolutePath, options)).recycle()
}

/** Verify real pixels at thumbnail scale while preserving the original bytes on disk. */
internal fun drawingPhotoSampleSize(width: Int, height: Int): Int {
    require(width in 1..32_768 && height in 1..32_768 && width.toLong() * height <= 200_000_000L)
    var sample = 1
    while (maxOf(width, height) > 512 * sample) sample *= 2
    return sample
}
