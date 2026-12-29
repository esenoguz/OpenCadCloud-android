package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private fun withVerifiedDrawing(
    context: Context,
    bytes: ByteArray,
    frame: PathFrame,
    block: (reopen: () -> List<DraftEntry>, publish: (DraftCommand) -> Unit) -> Unit,
) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "overlap-").toFile()
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$key".also { prefs.add(it) }, mode)
    }
    try {
        val file = File(root, "lines.dwg").apply { writeBytes(bytes) }
        registerVerifiedPlan(app, bytes)
        val uri = Uri.fromFile(file)
        fun reopen(): List<DraftEntry> {
            val data = file.readBytes()
            check(CadEngine.simplePlan(data).isNotEmpty())
            return readDraftCatalog(CadEngine.catalog(data, 3).decodeToString(), frame.x, frame.y, frame.scale)
        }
        fun publish(command: DraftCommand) {
            val binding = DraftBinding(uri.toString(), CadTextGlyphs.sha256(file), "${frame.x}:${frame.y}:${frame.scale}")
            val request = DrawingSaveRequest(file, uri, uri, file.name, DoubleArray(4),
                command.payload(frame.x, frame.y, frame.scale), command.color, command.handle, command.delete,
                true, emptyList(), binding, emptyList())
            val result = DrawingSaveCoordinator.save(app, request).get(30, TimeUnit.SECONDS)
            check(result.target == uri && result.hash != binding.revision &&
                CadTextGlyphs.sha256(file) == result.hash && trustedPlan(app, result.hash) != null)
        }
        block(::reopen, ::publish)
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

/** Feed the actual chooser result through the Android writer and read each published DWG. */
internal fun checkCoincidentLineSave(context: Context, pick: (List<DraftEntry>) -> Long) {
    val xy = doubleArrayOf(-.5, .0, .5, .0)
    val bytes = CadEngine.draftLine(CadEngine.draftLine(CadFixtures.blank(), xy, 1), xy, 5)
    withVerifiedDrawing(context, bytes, PathFrame(.0, .0, 1.0)) { reopen, publish ->
        val hits = draftHits(reopen(), DrawingTransform(200, 200, 1f), Offset(100f, 100f), 24f, 2f)
        check(hits.size == 2 && hits.first().layerId == hits.last().layerId)
        val selected = pick(hits)
        val other = hits.single { it.handle != selected }
        val entry = hits.single { it.handle == selected }
        check(other.command.color == 1 && entry.command.color == 5)
        publish(entry.command.copy(color = 3))
        val edited = reopen()
        check(edited.size == 2 && other in edited)
        val changed = edited.single { it.handle == selected }
        check(changed.command == entry.command.copy(color = 3))
        publish(changed.command.copy(delete = true))
        check(reopen().single() == other)
    }
}

internal fun checkPathSave(context: Context, path: DraftCommand) {
    val frame = PathFrame(500000.0, 4500000.0, 73.0)
    check(path.tool == DraftTool.POLYLINE && path.points.size == 3)
    val tiny = path.copy(closed = true, points = listOf(MeasurePoint(.0, .0),
        MeasurePoint(1.0, 1.0), MeasurePoint(1e-10, .0)))
    check(tiny.valid() && !tiny.validEdges(frame))
    check(runCatching { tiny.payload(frame.x, frame.y, frame.scale) }.isFailure)
    check(tiny.copy(closed = false).validEdges(frame))
    withVerifiedDrawing(context, CadFixtures.blank(), frame) { reopen, publish ->
        publish(path)
        val saved = reopen().single().command
        check(saved.tool == path.tool && saved.closed == path.closed && saved.color == path.color)
        check(saved.sourcePoints == path.points.map { it.worldPoint(frame.x, frame.y, frame.scale, null) })
    }
}
