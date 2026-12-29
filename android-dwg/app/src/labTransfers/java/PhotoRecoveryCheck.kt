package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Exercise a real provider denial using only a disposable DWG and sandboxed follow-ups. */
internal fun checkPhotoRecovery(context: Context, signedIn: Boolean, importOnly: Boolean = false) {
    val name = "photo-recovery-" + UUID.randomUUID()
    val folder = File(context.filesDir, "drawings/$name")
    val root = File(context.cacheDir, name)
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences("$name-$key".also { prefs.add(it) }, mode)
    }
    check(folder.mkdirs() && root.mkdirs())
    val original = File(folder, "plan.dwg")
    try {
        val sample = CadFixtures.sample()
        original.writeBytes(sample)
        val hash = CadTextGlyphs.sha256(original)
        val key = Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(sample), Base64.NO_WRAP)
        check(app.getSharedPreferences("verified-exports", 0).edit().putBoolean(key, true).commit())
        val uri = DocumentsContract.buildDocumentUri(context.packageName + ".documents", "$name/plan.dwg")
        val image = File(root, "photo.png")
        val bitmap = Bitmap.createBitmap(24, 36, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val account = if (signedIn) {
            val session = org.json.JSONObject().put("base", "https://photos.invalid")
                .put("account", "sample").put("expires", System.currentTimeMillis() + 60000)
            CloudSessionStore(app).save(session.toString())
            "https://photos.invalid/sample"
        } else ""
        val sourcePhotos = DrawingPhotoStore(app, account, uri.toString())
        if (importOnly) {
            val sessions = CloudSessionStore(app)
            val binding = DraftBinding(uri.toString(), hash, "0:0:1")
            val request = PhotoImportTarget.capture(binding, account, sessions.sessionRevision(), MeasurePoint(10.0, 20.0), 90.0)
            val buffer = java.io.ByteArrayOutputStream()
            java.io.ObjectOutputStream(buffer).use { it.writeObject(request) }
            val target = java.io.ObjectInputStream(buffer.toByteArray().inputStream()).use { it.readObject() as PhotoImportTarget }
            check(target == request)
            check(!target.matches(binding.copy(revision = "changed"), account, sessions.sessionRevision()))
            check(!target.matches(binding, "other", sessions.sessionRevision()))
            val publication = PhotoPublication(sessions, account, target, binding)
            val added = sourcePhotos.add(target.x, target.y, image.path, target.angle, publication)
            if (signedIn) {
                sessions.clear()
                check(!target.matches(binding, account, sessions.sessionRevision()))
                check(runCatching { sourcePhotos.add(11.0, 21.0, image.path, null, publication) }.isFailure)
            }
            check(sourcePhotos.list().single() == added)
            return
        }
        val pin = sourcePhotos.add(10.0, 20.0, image.path, 90.0)
        check(original.setReadOnly())
        check(context.contentResolver.openInputStream(uri)!!.use { it.readBytes().contentEquals(sample) })
        check(runCatching { context.contentResolver.openFileDescriptor(uri, "rw")!!.close() }.isFailure)
        val request = DrawingSaveRequest(original, uri, uri, original.name, DoubleArray(4),
            "0 0 1 2 1 2 3 4\n", 7, 0L, delete = false, drawing = true, batch = emptyList(),
            binding = DraftBinding(uri.toString(), hash, "0:0:1"), submitted = emptyList())
        val saved = DrawingSaveCoordinator.save(app, request).get(30, TimeUnit.SECONDS)
        check(saved.target == Uri.fromFile(saved.source) && saved.source.canonicalFile.startsWith(root.canonicalFile))
        check(saved.hash != hash && CadTextGlyphs.sha256(saved.source) == saved.hash)
        check(CadTextGlyphs.sha256(original) == hash && saved.message.isNotBlank())
        val bytes = saved.source.readBytes()
        check(CadEngine.simplePlan(bytes).isNotEmpty())
        val lines = readDraftCatalog(CadEngine.catalog(bytes, 3).decodeToString(), 0.0, 0.0, 1.0)
        val added = lines.single { it.command.points == listOf(MeasurePoint(1.0, 2.0), MeasurePoint(3.0, 4.0)) }
        check(added.command.tool == DraftTool.LINE && added.command.color == 7)
        check(DrawingPhotoStore(app, "other", saved.target.toString()).all().isEmpty())
        if (signedIn) check(DrawingPhotoStore(app, "", saved.target.toString()).all().isEmpty())
        check(saved.message.contains(ui("Kaynak konuma yazılamadı.")))
        val restored = DrawingPhotoStore(app, account, saved.target.toString())
        val copy = restored.list().single()
        check(copy.id != pin.id && copy.path != pin.path && copy == pin.copy(id = copy.id, path = copy.path))
        check(CadTextGlyphs.sha256(File(copy.path)) == CadTextGlyphs.sha256(image))
        restored.remove(copy.id)
        check(sourcePhotos.list().single() == pin && File(pin.path).isFile)
    } finally {
        original.setWritable(true)
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
        folder.deleteRecursively()
    }
}
