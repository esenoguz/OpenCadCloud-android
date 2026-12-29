package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun checkPlanLimit(context: Context, pen: Boolean) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "plan-limit-").toFile()
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$key".also { prefs.add(it) }, mode)
    }
    try {
        val fixture = if (pen) "pen-limit" else "plan-limit"
        val bytes = context.assets.open("synthetic/$fixture.dwg").use { it.readBytes() }
        val target = File(root, "plan.dwg").apply { writeBytes(bytes) }
        val hash = CadTextGlyphs.sha256(target)
        check(CadEngine.simplePlan(bytes).isNotEmpty())
        registerVerifiedPlan(app, bytes)
        checkNotNull(trustedPlan(app, hash))
        val uri = Uri.fromFile(target)
        val batch = if (pen) listOf(
            MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), "1 0 1 2 0 4100 100 4100\nPEN 30", 3)
        ) else emptyList()
        val request = DrawingSaveRequest(target, uri, uri, target.name, DoubleArray(4),
            if (pen) batch.first().note else "0 0 1 2 0 102 100 102\n", if (pen) 3 else 7, 0L, delete = false, drawing = true,
            batch = batch, binding = DraftBinding(uri.toString(), hash, "0:0:1"), submitted = emptyList())
        val saved = DrawingSaveCoordinator.save(app, request).get(120, TimeUnit.SECONDS)
        check(saved.target == uri && saved.hash != hash && CadTextGlyphs.sha256(target) == saved.hash)
        check(trustedPlan(app, saved.hash) == null)
        fun catalog(name: String): String {
            val folder = File(root, name).apply { check(mkdir()) }
            target.copyTo(File(folder, "input.dwg"))
            val result = CompletableFuture<String?>()
            Handler(Looper.getMainLooper()).post {
                val writer = MarkupWriter(app)
                if (pen) writer.pens(folder) { result.complete(it) }
                else writer.drawings(folder) { result.complete(it) }
            }
            result.get(60, TimeUnit.SECONDS)?.let { error(it) }
            return File(folder, "markups.json").readText()
        }
        val json = catalog("catalog")
        if (pen) {
            val scene = decodeFixture(context, target, File(root, "reopened.scene"))
            val handles = scene.getJSONArray("penHandles")
            val visible = (0 until handles.length()).map { handles.getLong(it) }.toSet()
            check(visible.size == 4097) { "Reopened ${visible.size} pen handles" }
            val strokes = savedPens(json, visible, 0.0, 0.0, 1.0)
            check(strokes.size == 4097 && strokes.all { it.removal != null })
            check(strokes.sumOf { it.ink.points.size } == 100002)
            val added = strokes.single { it.ink.color == 3 }
            check(added.ink.points == listOf(MeasurePoint(0.0, 4100.0), MeasurePoint(100.0, 4100.0)))
            val binding = requireNotNull(request.binding).copy(revision = saved.hash)
            val edits = PenEdits().erase(strokes, added.ink.points, 0.5)
            check(edits.erased == setOf(added.handle) && edits.strokes.isEmpty())
            val writes = edits.writes(binding, strokes)
            val erase = writes.single()
            val next = request.copy(source = saved.source, binding = binding, batch = writes,
                rect = erase.rect, note = erase.note, color = erase.color)
            val erased = DrawingSaveCoordinator.save(app, next).get(120, TimeUnit.SECONDS)
            check(erased.target == uri && erased.hash != saved.hash && CadTextGlyphs.sha256(target) == erased.hash)
            val reopened = decodeFixture(context, target, File(root, "erased.scene"))
            val remaining = reopened.getJSONArray("penHandles")
            val ids = (0 until remaining.length()).map { remaining.getLong(it) }.toSet()
            check(ids == visible - added.handle) { "Unexpected remaining handles: ${ids.size}" }
            val kept = savedPens(catalog("erased"), ids, 0.0, 0.0, 1.0)
            check(kept.associate { it.handle to it.ink } ==
                strokes.filterNot { it.handle == added.handle }.associate { it.handle to it.ink })
            check(kept.all { it.removal != null })
            return
        }
        val lines = readDraftCatalog(json, 0.0, 0.0, 1.0)
        for ((y, color) in listOf(101.0 to 1, 102.0 to 7)) {
            val pair = listOf(MeasurePoint(0.0, y), MeasurePoint(100.0, y))
            check(lines.single { it.command.points == pair }.command.color == color)
        }
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}
