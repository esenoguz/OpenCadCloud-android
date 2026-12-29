package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import org.json.JSONObject

/** One disposable job per instrumentation process. No activity, URI, account or network access. */
internal fun checkSyntheticScene(context: Context, request: String, report: Bundle) {
    require(!request.startsWith("compare-") && !request.endsWith("-libre")) {
        "Run comparisons against the separate reference APK."
    }
    val inspect = request.startsWith("inspect-")
    val sample = request.removePrefix("inspect-")
    if (inspect) require(BuildConfig.READER_BENCH && sample in setOf("paper-fields", "paper-title", "paper-layout", "paper-frame", "engineering-labels", "block-labels", "block-aligned", "block-fitted", "block-mirrored", "block-curves", "block-midpoints", "block-continuous", "continuous-curves", "plinegen", "survey-view", "clip-curves", "clip-paths", "clip-inverse", "clip-ink", "curve-array", "shallow-paths", "dense-poly", "dense-budget", "block-points", "block-hatches", "linked-hatch", "curved-hatch", "door-tags", "door-array", "proxy-valid", "ray-valid", "faces", "splines", "loop-splines", "legacy-paths", "polyface"))
    val line = when (sample) {
        "indexed-curves", "plain-text", "AC1021-view", "AC1024-paper-layout", "AC1027-paper-layout" -> null
        "proxy-valid", "proxy-curves", "empty-xref", "dense-budget", "dense-excess", "curve-array-excess", "dense-poly", "dense-poly-excess", "clip-curves", "clip-paths", "clip-ink", "layer-frame", "table-precision", "engineering-labels", "one-way-hatch", "mixed-edit", "mixed-palette", "serial-ink", "survey-path", "survey-measure", "survey-box", "survey-ink", "header-route", "compat-plinegen", "plinegen", "last-line", "legacy-last-lines", "paper-frame", "paper-layout", "paper-title", "paper-fields" -> null
        "ray-valid" -> if (inspect) null else "0 20 40 20"
        "faces", "splines", "loop-splines", "legacy-paths", "polyface", "linked-hatch", "curved-hatch", "door-tags", "door-array" -> "10 70 110 70"
        "clip-inverse" -> "1 4.5 5 4.5"
        "long-owner" -> "0 268 272 268"
        "dense" -> "0 268 269 268"
        "survey-view" -> if (inspect) null else "0 160 160 160"
        "large-paths" -> "0 260 260 260"
        "sparse", "shallow-paths", "curve-array", "block-points", "block-hatches" -> "10 20 30 20"
        "continuous-curves" -> "10 7 30 7"
        "block-continuous" -> "10 20 30 20"
        "block-curves", "block-midpoints", "block-labels", "block-aligned", "block-fitted", "block-mirrored", "large-ink", "large-box", "box-frame" -> null
        else -> error("Unknown fixture")
    }
    val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "scene-check").toFile()
    val verifier = Executors.newSingleThreadExecutor()
    try {
        fun fixture(name: String) = context.assets.open("synthetic/$name.dwg").use { it.readBytes() }
        if (sample == "indexed-curves") {
            // Exercise the indexed path even though these known drawings fit the compact reader.
            for (name in listOf("ray-valid", "proxy-valid")) {
                val input = File(root, "$name.dwg").apply { writeBytes(fixture(name)) }
                val output = File(root, "$name.scene")
                NativeText.initialize(context.assets, input)
                val json = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { source ->
                    JSONObject(com.opencadcloud.acadrust.CadEngine.readLarge(source.fd) { packet ->
                        NativeEngine.decode(input.path, output.path, 256L shl 20, 0, false, large = packet)
                    })
                }
                val missing = DrawingAccuracy.read(json).missing
                report.putString(name, "segments=${json.optInt("segments")} skipped=$missing")
                check(missing.isEmpty()) { "$name $missing" }
                val snaps = SnapIndex.read(File(output.path + ".snap"))
                val scale = json.getDouble("modelScale")
                fun pick(x: Double, y: Double, mode: SnapMode) {
                    val target = MeasurePoint((x - json.getDouble("modelOriginX")) / scale,
                        (y - json.getDouble("modelOriginY")) / scale)
                    checkNotNull(snaps.nearest(target, .001 / scale, SnapOptions(setOf(mode)))) {
                        "$name missing $mode at $x $y"
                    }
                }
                pick(10.0, 10.0, SnapMode.CENTER)
                pick(30.0, 10.0, SnapMode.CENTER)
                pick(35.0, 10.0, SnapMode.ENDPOINT)
                pick(30.0, 15.0, SnapMode.ENDPOINT)
                val offset = 5.0 / kotlin.math.sqrt(2.0)
                pick(30.0 - offset, 10.0 - offset, SnapMode.MIDPOINT)
            }
            return
        }
        val original = fixture(when (sample) {
            "survey-ink", "survey-box", "survey-measure", "survey-path" -> "survey-view"
            "serial-ink", "header-route" -> "AC1018-poly"
            "compat-plinegen" -> "plinegen"
            "legacy-last-lines" -> "AC1024-last-line"
            "large-ink", "large-box" -> "large-paths"
            "plain-text", "clip-ink", "table-precision" -> "clip-inverse"
            "layer-frame" -> "clip-inverse-line-added"
            else -> sample
        })
        val input = File(root, "input.dwg").apply { writeBytes(original) }
        if (sample == "empty-xref" && !inspect) {
            val failure = runCatching {
                decodeFixture(context, input, File(root, "9".repeat(64) + ".scene"))
            }.exceptionOrNull()
            check(failure?.message?.contains("ACadRust") == true) { "Expected explicit refusal, got $failure" }
            check(input.readBytes().contentEquals(original))
            report.putString("unsupported", "ACadRust rejected XREF and preserved input")
            return
        }
        val writer = MarkupWriter(context)
        fun runWriter(start: ((String?) -> Unit) -> Unit) {
            val saved = CountDownLatch(1)
            var failure: String? = null
            start {
                failure = it
                saved.countDown()
            }
            check(saved.await(90, TimeUnit.SECONDS)) { "Writer timed out" }
            check(failure == null) { failure.orEmpty() }
        }
        if (sample == "plain-text") {
            val a = MeasurePoint(15.0, 10.0)
            val b = MeasurePoint(85.0, 45.0)
            val text = "Ölçü 12,50\nÇatı"
            val draft = DraftCommand(DraftTool.MTEXT, listOf(a, b), text = text, color = 3)
            val packet = checkNotNull(planStandaloneText(draft.payload(0.0, 0.0, 1.0), draft.color))
            val core = com.opencadcloud.acadrust.CadEngine
            val data = core.boxBatch(CadFixtures.blank(), packet)
            check(org.json.JSONArray(core.catalog(data, 0).decodeToString()).length() == 0)
            val key = android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                .digest(data), android.util.Base64.NO_WRAP)
            val authored = File(root, "plain.dwg").apply { writeBytes(data) }
            val view = decodeFixture(context, authored, File(root, "1".repeat(64) + ".scene"), planKey = key)
            check(view.getString("dwgReader") == "ACadRust" && view.getInt("textOutlines") > 0)
            val box = MarkupDraft(a, b, "Kutu", 1, true)
            val mixed = core.boxBatch(data, checkNotNull(planBoxBatch(box.drawingWrites(0.0, 0.0, 1.0))))
            check(org.json.JSONArray(core.catalog(mixed, 0).decodeToString()).length() == 1)
            val command = ExternalMarkup(ExternalMarkup.Kind.BOX_ADD, packet)
            runWriter { done -> writer.external(root, command, done) }
            val out = File(root, "output.dwg")
            val imported = decodeFixture(context, out, File(root, "2".repeat(64) + ".scene"))
            check(imported.getString("dwgReader") == "ACadRust" && imported.getInt("textOutlines") > 0)
            check(input.readBytes().contentEquals(original))
            report.putString("plainText", "Authored and imported reopened, separate box catalog verified")
            return
        }
        if (sample == "header-route") {
            val opener = DrawingOpenCoordinator(context, RecentDrawings(File(root, "history")), LocalDrawings(File(root, "plans")))
            val copy = File(root, "stage.dwg")
            val staged = opener.stage(android.net.Uri.fromFile(input), null, copy, input.length(), null, null) { true }
            check(staged.tryExternalReader)
            val json = decodeFixture(context, copy, File(root, "0".repeat(64) + ".scene"))
            check(json.getString("dwgReader") == "ACadRust" && json.getInt("segments") > 0)
            report.putInt("segments", json.getInt("segments"))
            return
        }
        if (sample == "serial-ink") {
            val strokes = listOf(10, 30).map { y ->
                MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0), "1 0 1 2 10 $y 25 $y\nPEN 30", 1)
            }
            runWriter { done -> writer.batch(root, strokes, true, null, verifier, done = done) }
            check(input.readBytes().contentEquals(original))
            check(root.listFiles().orEmpty().none { it.name.startsWith("batch-") })
            val folder = File(root, "catalog").apply { check(mkdir()) }
            val result = File(root, "output.dwg").copyTo(File(folder, "input.dwg"))
            runWriter { writer.pens(folder, it) }
            val json = File(folder, "markups.json").readText()
            val scene = decodeFixture(context, result, File(root, "serial.scene"))
            val ids = scene.getJSONArray("penHandles")
            val visible = (0 until ids.length()).map { ids.getLong(it) }.toSet()
            val saved = savedPens(json, visible, 0.0, 0.0, 1.0)
            check(saved.map { it.ink.points }.toSet() == setOf(10.0, 30.0).map { y ->
                listOf(MeasurePoint(10.0, y), MeasurePoint(25.0, y))
            }.toSet())
            report.putString("serial", "Preserved original and reopened both AC1018 strokes")
            return
        }
        if (sample == "compat-plinegen") {
            runWriter { writer.drawing(root, "1 0 1 3 60 10 85 45 105 10\n", 4, it, 0x4BL, allowExternalLine = false) }
            val candidate = File(root, "output.dwg")
            check(candidate.length() in 1L..1048576L)
            val result = File.createTempFile("compat-plinegen-", ".dwg", context.cacheDir)
            candidate.inputStream().use { source -> result.outputStream().use { source.copyTo(it) } }
            report.putString("inventoryFile", result.name)
            return
        }
        if (sample == "legacy-last-lines") {
            val engine = com.opencadcloud.acadrust.CadEngine
            for (version in listOf("AC1024", "AC1027")) {
                val stem = "$version-last-line"
                val source = if (version == "AC1024") original else fixture(stem)
                val entry = readDraftCatalog(checkNotNull(engine.externalLineCatalog(source)).decodeToString(),
                    0.0, 0.0, 1.0).single()
                val xy = doubleArrayOf(10.0, 20.0, 100.0, 20.0)
                val empty = checkNotNull(engine.changeExternalLine(source, 5, entry.handle, xy, 3))
                check(empty.contentEquals(fixture("$stem-empty")))
                check(checkNotNull(engine.externalLine(empty, xy, 7)).contentEquals(fixture("$stem-redrawn")))
                val ink = checkNotNull(engine.externalPens(empty, "1 0 1 0 1 2 10 20 100 20\nPEN 30".toByteArray()))
                check(ink.contentEquals(fixture("$stem-ink")))
                val pen = org.json.JSONArray(checkNotNull(engine.externalPenCatalog(ink)).decodeToString())
                check(pen.length() == 1)
                val id = pen.getJSONObject(0).getLong("handle")
                val erase = "1 $id 1 0 1 2 10 20 100 20\nERASE_PEN".toByteArray()
                val erased = checkNotNull(engine.externalPens(ink, erase))
                check(erased.contentEquals(fixture("$stem-erased")))
                check(checkNotNull(engine.externalPenCatalog(erased)).decodeToString() == "[]")
                val file = File(root, "$stem-erased.dwg").apply { writeBytes(erased) }
                val key = CadTextGlyphs.sha256(file)
                val output = File(root, "$key.scene")
                val info = decodeFixture(context, file, output)
                check(info.getString("dwgReader") == "ACadRust" && info.getBoolean("emptyScene"))
                check(SceneCache.validReport(info::opt))
                val controller = RendererController(
                    context.getSystemService(ActivityManager::class.java), output, null, null, verifier,
                ) { true }
                val scene = controller.prepare(info, false, null, SceneDirectory(root, key), quiet = true)
                check(scene.snaps.nearest(MeasurePoint(0.0, 0.0), 100.0) == null)
                report.putString(version, "Last LINE deleted, redrawn, final pen erased and empty scene prepared")
            }
            return
        }
        if (sample == "last-line") {
            val engine = com.opencadcloud.acadrust.CadEngine
            val xy = doubleArrayOf(10.0, 20.0, 100.0, 20.0)
            val entry = readDraftCatalog(checkNotNull(engine.externalLineCatalog(original)).decodeToString(),
                0.0, 0.0, 1.0).single()
            val empty = checkNotNull(engine.changeExternalLine(original, 5, entry.handle, xy, 3))
            check(empty.contentEquals(fixture("last-line-empty")))
            val file = File(root, "empty.dwg").apply { writeBytes(empty) }
            val key = "0".repeat(64)
            val output = File(root, "$key.scene")
            val info = decodeFixture(context, file, output)
            check(info.getString("dwgReader") == "ACadRust" && info.getBoolean("emptyScene"))
            val controller = RendererController(
                context.getSystemService(ActivityManager::class.java), output, null, null, verifier,
            ) { true }
            val scene = controller.prepare(info, false, null, SceneDirectory(root, key), quiet = true)
            check(scene.snaps.nearest(MeasurePoint(0.0, 0.0), 100.0) == null)
            check(checkNotNull(engine.externalLine(empty, xy, 7)).contentEquals(fixture("last-line-redrawn")))
            val note = "1 0 1 3 10 20 20 30 40 10\n"
            val added = checkNotNull(engine.externalPaths(empty, checkNotNull(encodeSourcePath(note, 3, 0, false))))
            val path = readDraftCatalog(checkNotNull(engine.externalLineCatalog(added)).decodeToString(),
                0.0, 0.0, 1.0).single()
            val removed = checkNotNull(engine.externalPaths(added, checkNotNull(encodeSourcePath(note, 3, path.handle, true))))
            check(checkNotNull(engine.importPlan(removed)).takeLast(8).take(4).toByteArray().decodeToString() == "EMP1")
            report.putString("externalBlank", "Deleted last LINE, prepared empty scene, added LINE and cycled path")
            return
        }
        if (sample == "mixed-edit" || sample == "mixed-palette") {
            fun catalog(data: ByteArray) = readDraftCatalog(
                checkNotNull(com.opencadcloud.acadrust.CadEngine.externalLineCatalog(data)).decodeToString(),
                0.0, 0.0, 1.0)
            val before = catalog(original)
            check(before.map { it.command.color } == listOf(1, 3, 2))
            val path = before[1]
            val packet = checkNotNull(encodeSourcePath("1 0 1 3 60 10 85 45 105 10\n", 3, path.handle, false))
            val changed = checkNotNull(com.opencadcloud.acadrust.CadEngine.externalPaths(original, packet))
            val after = catalog(changed)
            check(before.map { it.handle } == after.map { it.handle })
            check(after[1].command.points[1] == MeasurePoint(85.0, 45.0))
            check(before[0] == after[0] && before[2] == after[2])
            check(input.readBytes().contentEquals(original))
            report.putString("catalog", "ACadRust returned three editable entries and reopened the path edit")
            return
        }
        if (sample == "table-precision") {
            fun write(folder: File, body: String, handle: Long): File {
                val packet = checkNotNull(encodePlanTable(body, 7, handle, false))
                val command = ExternalMarkup(ExternalMarkup.Kind.TABLE, packet)
                runWriter { done -> writer.external(folder, command, done) }
                return File(folder, "output.dwg")
            }
            fun reopen(file: File, name: String): Pair<File, CoordinateTable> {
                val folder = File(root, name).apply { check(mkdir()) }
                val source = file.copyTo(File(folder, "input.dwg"))
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(source.readBytes()).digestHex()
                val binding = DraftBinding(source.toURI().toString(), hash, "500000:4500000:73")
                runWriter { writer.coordinates(folder, it) }
                return folder to coordinateCatalog(File(folder, "markups.json").readText(), binding).single()
            }
            val prefix = "7 1 0.02 3 0.1 -0.3 "
            val binding = DraftBinding(input.toURI().toString(), java.security.MessageDigest.getInstance("SHA-256").digest(original).digestHex(), "0:0:1")
            val first = MeasurePoint(0.03125, -0.03125, -0.000001)
            val initial = CoordinateTable(binding, MeasurePoint(0.1, -0.3), 0.02,
                listOf(first, MeasurePoint(3.3333, 4.4444)), hasZ = true)
            val x = xyValue(first.x).toDouble()
            val y = xyValue(first.y).toDouble()
            val body = prefix + "$x $y 3.3333 4.4444\n0.0 -"
            val (edit, saved) = reopen(write(root, initial.payload(binding), 0), "edit")
            val recovered = saved.world(saved.rows.first(), listOf(500000.0, 4500000.0, 73.0))
            check(recovered.x == x && recovered.y == y && saved.rows.first().z == 0.0)
            check(saved.payload(saved.source) == body) { "Source drift: ${saved.payload(saved.source)}" }
            val moved = saved.copy(rows = saved.rows.moveCoordinate(0, 1))
            val expected = prefix + "3.3333 4.4444 $x $y\n- 0.0"
            check(moved.payload(saved.source) == expected)
            val changed = moved.copy(rows = listOf(MeasurePoint(0.0, 0.0), moved.rows.last()))
            check(changed.payload(saved.source).contains("500000.0 4500000.0 $x $y"))
            val prefs = "drawing-drafts-" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(saved.source.uri.toByteArray()).digestHex()
            val relocated = moved.copy(origin = MeasurePoint((1.0 - 500000) / 73, (-2.0 - 4500000) / 73),
                height = .04 / 73)
            val relocatedBody = relocated.payload(saved.source)
            val reopened = try {
                val slot = DraftMutation.TABLE_EDIT
                val other = saved.copy(handle = saved.handle + 1)
                val pending = JSONObject()
                val resized = checkNotNull(TablePlacement.changed(saved, saved.origin, relocated.height))
                check(resized.origin == null)
                saved.storeRows(pending, saved.rows, false, resized)
                check(TablePlacement.read(pending.getJSONObject(tableDraftKey(saved.handle))) == resized)
                saved.storeRows(pending, moved.rows, false, TablePlacement.changed(saved, relocated.origin, relocated.height))
                other.storeRows(pending, listOf(first), true)
                DraftJournal(context, saved.source, slot.slot).write(pending)
                val journal = DraftJournal(context, saved.source, slot.slot)
                val restored = checkNotNull(journal.restore())
                val rows = saved.restoreRows(restored.getJSONObject(tableDraftKey(saved.handle)))
                check(rows.last() === saved.rows.first())
                val placement = checkNotNull(TablePlacement.read(restored.getJSONObject(tableDraftKey(saved.handle))))
                val bodyAfterRestart = saved.copy(rows = rows, origin = checkNotNull(placement.origin),
                    height = checkNotNull(placement.height)).payload(saved.source)
                check(bodyAfterRestart == relocatedBody)
                val result = reopen(write(edit, bodyAfterRestart, moved.handle), "verify").second
                val uri = android.net.Uri.parse(saved.source.uri)
                val request = DrawingSaveRequest(input, uri, uri, input.name, DoubleArray(4),
                    bodyAfterRestart, 7, saved.handle, false, true, emptyList(), saved.source, emptyList())
                journal.prepareCurrentCommit(result.source.revision, slot, request)
                check(checkNotNull(journal.restore()).has(tableDraftKey(saved.handle)))
                val next = saved.source.copy(revision = result.source.revision)
                val remaining = checkNotNull(DraftJournal(context, next, slot.slot).restore())
                check(!remaining.has(tableDraftKey(saved.handle)))
                val entry = remaining.getJSONObject(tableDraftKey(other.handle))
                check(entry.getBoolean("importedZ") && other.restoreRows(entry) == listOf(first))
                result
            } finally {
                context.deleteSharedPreferences(prefs)
            }
            check(reopened.handle == saved.handle && reopened.payload(reopened.source) == relocatedBody)
            val surveyed = reopened.rows + MeasurePoint(0.0, 0.0, -12.5)
            val xyz = reopened.copy(rows = surveyed, hasZ = true)
            val last = reopen(write(File(root, "verify"), xyz.payload(xyz.source), xyz.handle), "survey").second
            check(last.hasZ && last.rows.map { it.z } == listOf(null, 0.0, -12.5))
            val frame = checkNotNull(last.source.frame.drawingFrame())
            val text = CoordinateExport(coordinateRows(last.rows, frame, last, true)).text()
            check(CoordinateImport.parse(text, frame, 0).single().rows.map { it.point.z } == listOf(null, 0.0, -12.5))
            report.putString("survey", "DWG and TXT retained missing, zero and negative Z")
            check(input.readBytes().contentEquals(original))
            report.putString("table", "XYZ $x $y 0.0 reordered, moved and resized after draft recovery and DWG reopen")
            return
        }
        if (sample == "linked-hatch" || sample == "one-way-hatch") {
            val folder = File(root, "one-way").apply { check(mkdir()) }
            File(folder, "input.dwg").writeBytes(fixture("one-way-hatch"))
            runWriter { writer.drawings(folder, it) }
            val listed = org.json.JSONArray(File(folder, "markups.json").readText())
            check(listed.length() == 1 && listed.getJSONObject(0).getJSONArray("points")
                .getJSONArray(0).getDouble(1) == 80.0) { "Unexpected editable boundaries $listed" }
            // The fixture's chord is handle 0x50. A stale selection bypasses listing.
            val originalBytes = fixture("one-way-hatch")
            for (delete in listOf(false, true)) {
                val step = File(root, "stale-$delete").apply { check(mkdir()) }
                val source = File(step, "input.dwg").apply { writeBytes(originalBytes) }
                val finished = CountDownLatch(1)
                var reason: String? = null
                val end = if (delete) 30 else 31
                writer.drawing(step, "0 0 1 2 43 30 57 $end\n", 3, {
                    reason = it
                    finished.countDown()
                }, 0x50L, delete, allowExternalLine = true)
                check(finished.await(45, TimeUnit.SECONDS) && reason == "Bu kaynak değiştirilemez.") {
                    "Expected boundary rejection, delete=$delete, received $reason"
                }
                check(source.readBytes().contentEquals(originalBytes))
                check(!File(step, "output.dwg").exists() && !File(step, "donor.dwg").exists())
            }
            report.putString("oneWay", "Stale edit and delete blocked before donor creation")
            if (sample == "one-way-hatch") return
        }
        if (sample == "box-frame" || sample == "linked-hatch") {
            runWriter { writer.drawings(root, it) }
            check(org.json.JSONArray(File(root, "markups.json").readText()).length() == 0)
            report.putString("drafts", if (sample == "linked-hatch") "Boundaries protected" else "No frame")
        }
        val expected = when {
            sample == "large-box" -> {
                val text = "SALON 01\nÖlçü {A}".toByteArray()
                val payload = java.nio.ByteBuffer.allocate(37 + text.size)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putShort(1)
                    .putDouble(10.0).putDouble(10.0).putDouble(90.0).putDouble(40.0)
                    .put(1).putShort(text.size.toShort()).put(text).array()
                val command = ExternalMarkup(ExternalMarkup.Kind.BOX_ADD, payload)
                runWriter { done -> writer.external(root, command, done) }
                "survey-drawn"
            }
            sample == "plinegen" -> {
                fun edit(bytes: ByteArray, note: String, handle: Long, delete: Boolean = false): ByteArray {
                    val packet = checkNotNull(encodeSourcePath(note, 4, handle, delete))
                    return checkNotNull(com.opencadcloud.acadrust.CadEngine.externalPaths(bytes, packet))
                }
                // Match the host's intermediate vertex additions before each replacement.
                val extended = edit(original, "1 1 1 5 15 10 45 10 50 55 15 50 55 5\n", 0x4AL)
                val closed = edit(extended, "1 1 1 4 15 10 45 10 50 55 15 50\n", 0x4AL)
                val note = "1 0 1 3 60 10 85 45 105 10\n"
                val longer = edit(closed, "1 0 1 4 60 10 85 45 105 10 55 5\n", 0x4BL)
                val changed = edit(longer, note, 0x4BL)
                check(edit(changed, note, 0x4BL, true).contentEquals(fixture("plinegen-deleted")))
                File(root, "output.dwg").writeBytes(changed)
                "plinegen-edited"
            }
            sample == "clip-ink" || sample == "survey-ink" -> {
                val survey = sample == "survey-ink"
                val points = if (survey) "10 20 30 40" else "1 4.5 5 4.5"
                fun pen(folder: File, id: Long) {
                    val style = if (id == 0L) "PEN 30" else "ERASE_PEN"
                    val stroke = MarkupWrite(doubleArrayOf(0.0,0.0,1.0,1.0), "1 0 1 2 $points\n$style", 1, id)
                    val size = File(folder, "input.dwg").length()
                    val signature = String(original, 0, 6, Charsets.US_ASCII)
                    val payload = checkNotNull(externalPenBatch(signature, size, listOf(stroke)))
                    val command = checkNotNull(externalMarkup(signature, size, null, payload, null, null))
                    runWriter { done -> writer.external(folder, command, done) }
                }
                val folder = File(root, "draw").apply { check(mkdir()) }
                input.copyTo(File(folder, "input.dwg"))
                pen(folder, 0L)
                val drawn = File(folder, "output.dwg").readBytes()
                check(drawn.contentEquals(fixture(if (survey) "survey-view-pen" else "clip-inverse-pen-drawn")))
                val eraseFolder = File(root, "erase").apply { check(mkdir()) }
                val drawnInput = File(eraseFolder, "input.dwg").apply { writeBytes(drawn) }
                runWriter { writer.pens(eraseFolder, it) }
                val rows = org.json.JSONArray(File(eraseFolder, "markups.json").readText())
                check(rows.length() == 1)
                val id = rows.getJSONObject(0).getLong("handle")
                check(id > 0)
                pen(eraseFolder, id)
                check(drawnInput.readBytes().contentEquals(drawn))
                check(File(folder, "input.dwg").readBytes().contentEquals(original))
                File(eraseFolder, "output.dwg").copyTo(File(root, "output.dwg"))
                if (survey) "survey-view-pen-erased" else "clip-inverse-pen-erased"
            }
            sample == "large-ink" -> {
                val stroke = "1 0 1 0 1 2 10 20 30 40\nPEN 30".toByteArray()
                val command = ExternalMarkup(ExternalMarkup.Kind.PEN, stroke)
                runWriter { done -> writer.external(root, command, done) }
                "large-paths-pen"
            }
            line != null -> {
                runWriter { writer.drawing(root, "0 0 1 2 $line\n", 7, it, allowExternalLine = true) }
                "$sample-line-added"
            }
            else -> null
        }
        if (sample == "AC1021-view") {
            val opener = DrawingOpenCoordinator(context, RecentDrawings(File(root, "history")), LocalDrawings(File(root, "plans")))
            val staged = opener.stage(android.net.Uri.fromFile(input), null, File(root, "copy.dwg"), input.length(), null, null) { true }
            check(staged.tryExternalReader)
        }
        val drawing = if (sample == "survey-path") {
            val signature = String(original, 0, 6, Charsets.US_ASCII)
            var source = input
            fun savePath(name: String, path: DraftCommand, stale: Boolean = false): List<DraftEntry> {
                val folder = File(root, name).apply { check(mkdir()) }
                source.copyTo(File(folder, "input.dwg"))
                check(source.length() > DecoderMemory.EXTERNAL_IMPORT_BYTES)
                val packet = checkNotNull(encodeSourcePath(path.payload(0.0, 0.0, 1.0), path.color,
                    path.handle, path.delete))
                val command = checkNotNull(externalMarkup(signature, source.length(), null, null, null, null, path = packet))
                val output = File(folder, "output.dwg")
                runWriter { done ->
                    writer.external(folder, command, { error ->
                        if (stale) done(if (error == null) "Accepted outdated vertices" else null)
                        else done(error)
                    })
                }
                if (stale) {
                    check(!output.exists())
                    return emptyList()
                }
                source = output
                val read = File(folder, "catalog").apply { check(mkdir()) }
                output.copyTo(File(read, "input.dwg"))
                runWriter { writer.drawings(read, it) }
                return readDraftCatalog(File(read, "markups.json").readText(), 0.0, 0.0, 1.0)
            }
            val triangle = DraftCommand(DraftTool.POLYLINE, listOf(MeasurePoint(10.0, 160.0),
                MeasurePoint(40.0, 160.0), MeasurePoint(40.0, 170.0)), closed = true, color = 3)
            val added = savePath("add", triangle).single().command
            check(added.handle > 0 && added.closed && added.points == triangle.points)
            val rectangle = added.copy(points = added.points + MeasurePoint(10.0, 170.0), color = 4)
            val edited = savePath("edit", rectangle).single().command
            check(edited.handle == added.handle && edited.closed && edited.color == 4 && edited.points == rectangle.points)
            savePath("stale", added.copy(color = 4, delete = true), stale = true)
            check(savePath("delete", edited.copy(delete = true)).isEmpty())
            check(input.readBytes().contentEquals(original))
            report.putString("writer", "Closed path extended, stale removal rejected, current removal verified")
            source
        } else if (sample == "survey-measure") {
            val signature = String(original, 0, 6, Charsets.US_ASCII)
            var source = input
            fun stage(name: String): File {
                val folder = File(root, name).apply { check(mkdir()) }
                source.copyTo(File(folder, "input.dwg"))
                return folder
            }
            fun write(name: String, dim: ByteArray? = null, table: ByteArray? = null) {
                val folder = stage(name)
                check(source.length() > DecoderMemory.EXTERNAL_IMPORT_BYTES)
                val command = checkNotNull(externalMarkup(signature, source.length(), null, null, null, null,
                    dimension = dim, table = table))
                runWriter { done -> writer.external(folder, command, done) }
                source = File(folder, "output.dwg")
            }
            fun dimensions(name: String): List<DraftEntry> {
                val folder = stage(name)
                runWriter { writer.drawings(folder, it) }
                return readDraftCatalog(File(folder, "markups.json").readText(), 0.0, 0.0, 1.0)
                    .filter { it.command.tool in listOf(DraftTool.LINEAR, DraftTool.ALIGNED) }
            }
            fun tables(name: String): List<CoordinateTable> {
                val folder = stage(name)
                runWriter { writer.coordinates(folder, it) }
                val binding = DraftBinding(source.toURI().toString(), CadTextGlyphs.sha256(source), "0:0:1")
                return coordinateCatalog(File(folder, "markups.json").readText(), binding)
            }
            val body = "4 0 5 3 0 0 30 40 50 20\n"
            write("dim", dim = checkNotNull(encodePlanDimension(body, 3, 0, false)))
            val dim = dimensions("dim-read").single()
            check(dim.command.color == 3 && dim.command.tool == DraftTool.ALIGNED)
            val xy = "7 0 2 2 10 70 12.25 -6\n"
            write("xy", table = checkNotNull(encodePlanTable(xy, 7, 0, false)))
            val table = tables("xy-read").single()
            check(!table.hasZ && table.rows == listOf(MeasurePoint(12.25, -6.0)))
            val updated = "4 0 5 3 0 0 60 80 100 40\n"
            write("dim-edit", dim = checkNotNull(encodePlanDimension(updated, 1, dim.handle, false)))
            val xyz = "7 1 2 3 10 70 12.25 -6 60 80\n- 7.5"
            write("xyz", table = checkNotNull(encodePlanTable(xyz, 7, table.handle, false)))
            val changed = dimensions("dim-check").single()
            check(changed.handle == dim.handle && changed.command.color == 1 &&
                changed.command.points.take(2) == listOf(MeasurePoint(0.0, 0.0), MeasurePoint(60.0, 80.0)))
            write("dim-delete", dim = checkNotNull(encodePlanDimension(updated, 1, dim.handle, true)))
            val grown = tables("xyz-read").single()
            check(grown.handle == table.handle && grown.hasZ &&
                grown.rows == table.rows + MeasurePoint(60.0, 80.0, 7.5))
            write("table-delete", table = checkNotNull(encodePlanTable(xyz, 7, table.handle, true)))
            check(dimensions("dim-end").isEmpty() && tables("table-end").isEmpty())
            check(input.readBytes().contentEquals(original))
            report.putString("writer", "Dimension and XY to XYZ table edited and removed")
            source
        } else if (sample == "survey-box") {
            val signature = String(original, 0, 6, Charsets.US_ASCII)
            fun annotate(folder: File, add: ByteArray? = null, change: ByteArray? = null, cloud: ByteArray? = null): File {
                val source = File(folder, "input.dwg")
                check(source.length() > DecoderMemory.EXTERNAL_IMPORT_BYTES)
                val command = checkNotNull(externalMarkup(signature, source.length(), null, null, add, change, cloud))
                runWriter { done -> writer.external(folder, command, done) }
                return File(folder, "output.dwg")
            }
            val draft = MarkupDraft(MeasurePoint(10.0, 10.0), MeasurePoint(100.0, 50.0), "Ölçü", 1, true)
            var source = annotate(root, add = checkNotNull(planBoxBatch(draft.drawingWrites(0.0, 0.0, 1.0))))
            val stamp = 1_800_000_000L
            val item = MarkupWrite(doubleArrayOf(12.0, 60.0, 80.0, 30.0), "Duvar", 1)
            fun cloudStep(stage: String, entry: MarkupEntry? = null, delete: Boolean = false): List<MarkupEntry> {
                val folder = File(root, stage).apply { check(mkdir()) }
                source.copyTo(File(folder, "input.dwg"))
                val write = when {
                    delete -> item.copy(note = "")
                    entry != null -> item.copy(note = "Pencere", color = 3)
                    else -> item
                }
                val packet = checkNotNull(encodePlanCloudBatch(if (entry == null) stamp else stamp + 1,
                    entry?.handle?.toLong(16) ?: 0L, delete, write, emptyList()))
                source = annotate(folder, cloud = packet)
                val read = File(folder, "read").apply { check(mkdir()) }
                source.copyTo(File(read, "input.dwg"))
                runWriter { writer.list(read, it) }
                return readMarkupCatalog(File(read, "markups.json").readText(), 0.0, 0.0, 1.0)
            }
            val overBudget = checkNotNull(encodePlanCloudBatch(stamp, 0, false, item, List(129) { item }))
            check(com.opencadcloud.acadrust.CadEngine.externalClouds(original, overBudget) == null)
            val added = cloudStep("add-cloud")
            val cloud = added.single { !it.mtext }
            check(cloud.note == item.note && cloud.createdAt == stamp && cloud.rect == item.rect.toList())
            val box = added.single { it.mtext }
            check(box.note == "Ölçü" && box.handle != cloud.handle)
            var handle: String? = null
            for (stage in listOf("update", "delete", "reopen")) {
                val folder = File(root, stage).apply { check(mkdir()) }
                source.copyTo(File(folder, "input.dwg"))
                runWriter { writer.list(folder, it) }
                val entries = readMarkupCatalog(File(folder, "markups.json").readText(), 0.0, 0.0, 1.0)
                if (stage == "reopen") {
                    check(entries.isEmpty())
                    break
                }
                val entry = entries.single { it.mtext }
                check(entries.single { !it.mtext } == cloud)
                if (stage == "update") {
                    check(entry == box)
                } else {
                    check(entry.note == "Kapı")
                    val updated = cloudStep("edit-cloud", cloud)
                    check(updated.single { it.mtext } == entry)
                    val changed = updated.single { !it.mtext }
                    check(changed == cloud.copy(note = "Pencere", color = 3))
                    check(cloudStep("delete-cloud", changed, true).single() == entry)
                    // Delete the box from the latest revision, after removing the cloud.
                    source.copyTo(File(folder, "input.dwg"), overwrite = true)
                }
                if (handle == null) handle = entry.handle else check(handle == entry.handle && entry.color == 3)
                source = annotate(folder, change = checkNotNull(encodePlanBoxChange(entry.handle.toLong(16),
                    stage == "delete", entry.rect.toDoubleArray(), 3, "Kapı")))
            }
            check(input.readBytes().contentEquals(original))
            report.putString("writer", "MTEXT and cloud added, edited, removed and reopened")
            source
        } else if (expected == null) input else {
            val candidate = File(root, "output.dwg")
            check(candidate.readBytes().contentEquals(fixture(expected))) { "Host output mismatch" }
            report.putString("writer", "Byte match")
            candidate
        }
        if ((sample == "survey-view" && !inspect) || sample in setOf("continuous-curves", "block-continuous", "clip-inverse", "long-owner", "shallow-paths", "curve-array", "block-points", "block-hatches", "linked-hatch", "curved-hatch", "door-tags", "door-array", "faces", "splines", "loop-splines", "legacy-paths", "polyface") || (sample == "ray-valid" && !inspect)) {
            val (startX, _, endX, endY) = checkNotNull(line).split(' ')
            // Keep each input immutable. Resolve the draft handle through
            // the Android catalog before editing and again before removal.
            var source = drawing
            var firstHandle: Long? = null
            for (stage in listOf("edited", "removed")) {
                val folder = File(root, stage).apply { check(mkdir()) }
                source.copyTo(File(folder, "input.dwg"))
                runWriter { writer.drawings(folder, it) }
                val rows = org.json.JSONArray(File(folder, "markups.json").readText())
                check(rows.length() == 1)
                val handle = rows.getJSONObject(0).getString("handle").toLong(16)
                check(handle > 0 && (sample != "long-owner" || handle >= 0x10000))
                check(firstHandle == null || handle == firstHandle)
                firstHandle = handle
                if (sample == "clip-inverse" && stage == "removed") {
                    val entries = readDraftCatalog(rows.toString(), 0.0, 0.0, 1.0)
                    val entry = entries.single()
                    val moved = entry.command.copy(points = listOf(MeasurePoint(2.0, 1.0), MeasurePoint(4.0, 3.0)), color = 1)
                    val binding = DraftBinding("file:///check.dwg", "edited", "0:0:1")
                    val raw = DraftSession.wrap(binding, DraftSession.editState(moved, entry))
                    check(DraftSession.restore(binding.copy(revision = "other"), raw) == null)
                    val state = checkNotNull(DraftSession.restore(binding, raw))
                    val preview = checkNotNull(DraftSession.command(state.getJSONObject("command")))
                    check(preview == moved)
                    val originalEntry = checkNotNull(DraftSession.editSource(state, preview))
                    check(originalEntry == entry)
                    state.remove("original")
                    check(DraftSession.editSource(state, preview) == null)
                    val delete = originalEntry.command.copy(delete = true)
                    runWriter {
                        writer.drawing(folder, delete.payload(0.0, 0.0, 1.0), delete.color, it,
                            delete.handle, delete = true, allowExternalLine = true)
                    }
                    report.putString("editRecovery", "Original geometry and color restored")
                } else runWriter {
                    writer.drawing(folder, "0 0 1 2 $startX 0 $endX $endY\n", 3, it, handle,
                        delete = stage == "removed", allowExternalLine = true)
                }
                source = File(folder, "output.dwg")
                check(source.readBytes().contentEquals(fixture("$sample-line-$stage"))) {
                    "Host mismatch after $stage"
                }
            }
            report.putString("lineCycle", "Add, edit and remove matched")
        }
        val frame = "2.125:2.75:8.5"
        val hidden = if (sample == "layer-frame") {
            runWriter { writer.drawings(root, it) }
            val item = org.json.JSONArray(File(root, "markups.json").readText()).getJSONObject(0)
            LayerVisibility(mapOf(item.getString("layerHandle") to false))
        } else null
        fun prepare(): Pair<RendererController.Prepared, JSONObject> {
            val key = "0".repeat(64)
            val output = File(root, "$key.scene")
            val spec = hidden?.specification(frame, keepFrame = true).orEmpty()
            val json = if (sample == "layer-frame") {
                val hash = CadTextGlyphs.sha256(drawing)
                val key0 = "7".repeat(64)
                ModelPackets.writer(hash).use { source ->
                    val first = File(root, "$key0.scene")
                    val visible = decodeFixture(context, drawing, first, packetWriter = source)
                    check(visible.getString("dwgReader") == "ACadRust")
                    RendererController(context.getSystemService(ActivityManager::class.java), first, null, null, verifier) { true }
                        .prepare(visible, false, null, SceneDirectory(root, key0), quiet = true)
                    check(source.publish()) { "No sealed model" }
                }
                check(ModelPackets.reader("0".repeat(64)) == null)
                checkNotNull(ModelPackets.reader(hash)).use { reader ->
                    decodeFixture(context, drawing, output, spec, packetReader = reader).also {
                        check(it.optBoolean("modelPacketReused")) { "No packet reuse" }
                        report.putBoolean("modelPacketReused", true)
                    }
                }
            } else decodeFixture(context, drawing, output, spec)
            if (hidden != null) {
                json.put("exactKey", key)
                check(validOrderedLayerReport(json, spec, key)) { "Invalid hidden layer frame" }
                check(!validOrderedLayerReport(JSONObject(json.toString()).put("modelScale", 1.0), spec, key))
            }
            check(json.getString("dwgReader") == "ACadRust")
            check(json.getLong("droppedSnaps") == 0L && json.getLong("droppedCurves") == 0L)
            check(File(output.path + ".snap").length() > 0)
            val controller = RendererController(
                context.getSystemService(ActivityManager::class.java), output, null, null, verifier,
            ) { true }
            val scene = controller.prepare(json, false, null, SceneDirectory(root, key), quiet = true)
            return scene to json
        }
        val (scene, json) = prepare()
        if (inspect) {
            if (sample == "engineering-labels") {
                val actual = captureScene(context, scene.data, File(root, "rust.rgba"))
                run {
                    check(json.getInt("textOutlines") == 2) { "Expected TEXT and MTEXT outlines" }
                    val size = json.getDouble("modelScale")
                    fun verify(x: Double, y: Double, mode: SnapMode) {
                        val at = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        val hit = checkNotNull(scene.snaps.nearest(at, .001 / size, SnapOptions(setOf(mode)))) {
                            "${json.getString("dwgReader")} missing $mode at $x $y"
                        }
                        check(hypot(hit.point.x - at.x, hit.point.y - at.y) * size < 1e-6)
                    }
                    for (x in listOf(10.0, 110.0)) {
                        for (y in listOf(0.0, 60.0)) verify(x, y, SnapMode.ENDPOINT)
                        verify(x, 30.0, SnapMode.MIDPOINT)
                    }
                    for (y in listOf(0.0, 60.0)) verify(60.0, y, SnapMode.MIDPOINT)
                }
                // Only the scoped MTEXT run uses red. Count in either RGBA or BGRA order.
                val red = actual.indices.step(4).count { i ->
                    val a = actual[i].toInt() and 255
                    val b = actual[i + 2].toInt() and 255
                    maxOf(a, b) > 160 && minOf(a, b) < 80 && (actual[i + 1].toInt() and 255) < 80
                }
                check(red > 50) { "Missing colored text" }
                report.putInt("coloredPixels", red)
                report.putString("picks", "4 endpoints and 4 midpoints")
            }
            if (sample == "legacy-paths") {
                run {
                    val size = json.getDouble("modelScale")
                    fun verify(x: Double, y: Double, z: Double, mode: SnapMode) {
                        val at = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        val hit = scene.snaps.nearest(at, .001 / size, SnapOptions(setOf(mode)))
                        check(hit?.z == z) { "${json.getString("dwgReader")} $mode $x $y expected $z got $hit" }
                    }
                    verify(15.0, 10.0, -2.0, SnapMode.ENDPOINT)
                    verify(30.0, 10.0, 2.0, SnapMode.MIDPOINT)
                    verify(22.5, 30.0, 5.0, SnapMode.MIDPOINT)
                    verify(105.0, 50.0, 4.0, SnapMode.ENDPOINT)
                    verify(85.0, 30.0, 4.0, SnapMode.CENTER)
                }
                report.putString("pathHeights", "ACadRust passed")
            }
            if (sample in setOf("faces", "polyface", "linked-hatch", "curved-hatch")) {
                check(json.getInt("fillTriangles") > 0 && json.getInt("segments") > 0)
            }
            if (sample == "proxy-valid" || sample == "ray-valid") {
                check(DrawingAccuracy.read(json).missing.isEmpty())
            }
            if (sample == "splines" || sample == "loop-splines") {
                val loops = sample == "loop-splines"
                val segments = if (loops) 4096 + 1 + 5 * 32 else 195
                val probes = if (loops) {
                    // Clamped cubic seam and apex, periodic quadratic seam and opposite point.
                    listOf(30.0 to 10.0, 30.0 to 40.0, 85.0 to 10.0, 85.0 to 50.0)
                } else {
                    listOf(33.75 to 35.0, 85.0 to (110.0 / 3.0), 70.0 to 50.0)
                }
                run {
                    val index = SegmentSpatialIndex(scene.data)
                    val size = json.getDouble("modelScale")
                    check(json.getInt("segments") == segments) { "Unexpected spline segments ${json.getInt("segments")}" }
                    for ((x, y) in probes) {
                        val p = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        val hit = scene.snaps.nearestGeometry(p, .001 / size, index.query(p, .001 / size))
                        checkNotNull(hit) { "Missing spline point $x $y in ${json.getString("dwgReader")}" }
                    }
                }
                report.putInt("splineProbes", probes.size)
                report.putString("splinePicks", "ACadRust passed")
            }
            if (sample == "door-tags" || sample == "door-array") {
                val count = json.getInt("textOutlines")
                report.putInt("tagOutlines", count)
                val placements = if (sample == "door-array") 7 else 2
                check(count == 3 * placements)
                check(json.getInt("fillTriangles") + json.getInt("sharedFillTriangles") > 0)
            }
            if (sample == "block-hatches") {
                val fills = json.getInt("fillTriangles")
                // A placed circle can be stored as a shared block mesh or inline.
                val segments = json.getInt("segments") + json.getInt("sharedBlockSegments")
                check(fills == 88 && segments > 0)
                report.putInt("fillTriangles", fills)
                report.putInt("segments", segments)
                run {
                    val size = json.getDouble("modelScale")
                    val index = SegmentSpatialIndex(scene.data)
                    for ((x, y) in listOf(10.0 to 10.0, 12.0 to 11.0, 19.0 to 18.0)) {
                        val at = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        check(scene.snaps.nearest(at, .001 / size) == null)
                        check(scene.snaps.nearestGeometry(at, .001 / size, index.query(at, .001 / size)) == null)
                    }
                }
            }
            if (sample == "block-points") {
                run {
                    val size = json.getDouble("modelScale")
                    fun node(x: Double, y: Double) {
                        val at = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        val hit = scene.snaps.nearest(at, .001 / size, SnapOptions(setOf(SnapMode.NODE)))
                        check(hit?.z == 7.0) { "Wrong node at $x $y in ${json.getString("dwgReader")} $hit" }
                    }
                    repeat(6) { node(10.0 + 4 * it, 11.5) }
                    for (x in listOf(10.0, 15.0)) for (y in listOf(17.5, 21.5)) node(x, y)
                    node(17.5, 22.0)
                }
                report.putInt("nodePicksPerReader", 11)
            }
            if (sample == "block-continuous" || sample == "plinegen") {
                run {
                    val size = json.getDouble("modelScale")
                    fun pick(x: Double, y: Double, mode: SnapMode) {
                        val at = MeasurePoint((x - json.getDouble("modelOriginX")) / size,
                            (y - json.getDouble("modelOriginY")) / size)
                        val hit = checkNotNull(scene.snaps.nearest(at, .001 / size, SnapOptions(setOf(mode)))) {
                            "Missing $mode at $x $y"
                        }
                        check(hypot(hit.point.x-at.x, hit.point.y-at.y) * size < 1e-6)
                    }
                    if (sample == "plinegen") {
                        pick(50.0, 55.0, SnapMode.ENDPOINT)
                        pick(85.0, 45.0, SnapMode.ENDPOINT)
                        pick(20.0, 70.0, SnapMode.ENDPOINT)
                        pick(20.0, 46.0, SnapMode.ENDPOINT)
                        pick(8.0, 46.0, SnapMode.ENDPOINT)
                        pick(20.0, 58.0, SnapMode.MIDPOINT)
                        pick(14.0, 46.0, SnapMode.MIDPOINT)
                        return@run
                    }
                    pick(11.0, 10.0, SnapMode.MIDPOINT)
                    pick(12.0, 12.0, SnapMode.ENDPOINT)
                    pick(11.0, 12.0, SnapMode.CENTER)
                    pick(16.0, 20.0, SnapMode.MIDPOINT)
                    pick(17.0, 22.0, SnapMode.ENDPOINT)
                    pick(16.0, 22.0, SnapMode.CENTER)
                    pick(23.0, 20.0, SnapMode.MIDPOINT)
                    pick(19.0, 18.0, SnapMode.ENDPOINT)
                    pick(19.0, 20.0, SnapMode.CENTER)
                }
                report.putInt("continuousPicksPerReader", if (sample == "plinegen") 7 else 9)
            }
            if (sample == "block-midpoints") {
                run {
                    val size = json.getDouble("modelScale")
                    fun at(x: Double, y: Double) = MeasurePoint(
                        (x - json.getDouble("modelOriginX")) / size,
                        (y - json.getDouble("modelOriginY")) / size,
                    )
                    val options = SnapOptions(setOf(SnapMode.MIDPOINT))
                    fun midpoint(x: Double, y: Double, z: Double) {
                        val p = at(x, y)
                        val hit = scene.snaps.nearest(p, .001 / size, options)
                        check(hit?.z == z && hypot(hit.point.x - p.x, hit.point.y - p.y) * size < 1e-7) {
                            "${json.getString("dwgReader")} midpoint $x $y $z got $hit"
                        }
                    }
                    // Independent reference from 100,000 equal parameter intervals per quarter.
                    midpoint(10.353553390593, 11.853553390593, 5.0)
                    midpoint(12.594471891489, 11.902058195486, 7.0)
                    midpoint(17.594471891489, 21.902058195486, 7.0)
                    midpoint(16.545510603326, 21.228579955425, 5.0)
                    midpoint(16.367954587415, 16.687852864723, 7.0)
                    check(scene.snaps.nearest(at(16.43933982822, 21.29289321881), .001 / size, options) == null)
                    check(scene.snaps.nearest(at(28.0, 20.0), .001 / size, options) == null)
                }
            }
            if (sample == "block-curves" || sample == "continuous-curves") {
                run {
                    val index = SegmentSpatialIndex(scene.data)
                    val size = json.getDouble("modelScale")
                    fun at(x: Double, y: Double) = MeasurePoint(
                        (x - json.getDouble("modelOriginX")) / size,
                        (y - json.getDouble("modelOriginY")) / size,
                    )
                    val perpendicular = SnapOptions(setOf(SnapMode.PERPENDICULAR))
                    fun foot(x: Double, y: Double, ax: Double, ay: Double) {
                        val q = at(x, y)
                        val hit = checkNotNull(scene.snaps.pick(at(x + .002, y - .001), .01 / size,
                            null, perpendicular, at(ax, ay))) { "Missing normal at $x $y" }
                        check(hit.kind == 8 && hypot(hit.point.x - q.x, hit.point.y - q.y) * size < 1e-7)
                    }
                    // The nested INSERT maps local (x,y) to (28-3y,24-2x).
                    // Both half curves are symmetric about a principal axis.
                    fun feature(x: Double, y: Double, mode: SnapMode) {
                        val p = at(x, y)
                        val hit = scene.snaps.nearest(p, .001 / size, SnapOptions(setOf(mode)))
                        check(hit?.z == 0.0 && hypot(hit.point.x-p.x, hit.point.y-p.y) * size < 1e-6) {
                            "${json.getString("dwgReader")} $mode at $x $y got $hit"
                        }
                    }
                    feature(19.0, 22.0, SnapMode.ENDPOINT)
                    feature(16.0, 22.0, SnapMode.ENDPOINT)
                    feature(17.5, 22.0, SnapMode.CENTER)
                    feature(17.5, 21.0, SnapMode.MIDPOINT)
                    feature(17.5, 16.0, SnapMode.ENDPOINT)
                    feature(17.5, 20.0, SnapMode.ENDPOINT)
                    feature(17.5, 18.0, SnapMode.CENTER)
                    feature(16.0, 18.0, SnapMode.MIDPOINT)
                    report.putInt("mirroredFeaturesPerReader", 8)
                    foot(31.2, 21.6, 33.0, 24.0)
                    // The nested ellipse has world radii 1.5 and 2 after reflection.
                    val sine = kotlin.math.sqrt(.75)
                    val x = 17.5 - 1.5 * sine
                    foot(x, 17.0, x - sine / 1.5, 16.75)
                    report.putString("normalPicks", "Circle and mirrored ellipse")
                    // Mirrored arc, partial ellipse and independent circle.
                    for (p in listOf(at(19.0, 22.0), at(17.5, 16.0), at(32.0, 20.0))) {
                        val hits = index.query(p, .001 / size)
                        check(hits.isNotEmpty() && hits.all { it[4] == 2.0 }) {
                            "Unexpected chords ${json.getString("dwgReader")} $p ${hits.map { it[4] }}"
                        }
                    }
                    val crossing = SnapOptions(setOf(SnapMode.INTERSECTION))
                    check(scene.snaps.nearest(at(32.0, 20.0), .001 / size, crossing) == null) {
                        "Circle seam returned as intersection"
                    }
                }
                report.putString("curvePicks", "ACadRust passed")
            }
        }
        val scale = json.getDouble("modelScale")
        fun point(x: Double, y: Double) = MeasurePoint(
            (x - json.getDouble("modelOriginX")) / scale, (y - json.getDouble("modelOriginY")) / scale,
        )
        fun expect(x: Double, y: Double, mode: SnapMode = SnapMode.ENDPOINT) {
            val target = point(x, y)
            val hit = checkNotNull(scene.snaps.nearest(target, .001 / scale, SnapOptions(setOf(mode)))) {
                "Missing $mode at $x $y"
            }
            check(hypot(hit.point.x - target.x, hit.point.y - target.y) * scale < 1e-6)
        }
        when (sample) {
            "AC1021-view" -> {
                check(json.drawingLayers().any { it.name == "Ölçü" })
                expect(10.0, 20.0)
                expect(100.0, 20.0)
                check(!MarkupVersions.supports("AC1021"))
                report.putString("unicodeLayer", "Ölçü with both endpoints")
            }
            "AC1024-paper-layout", "AC1027-paper-layout",
            "paper-frame", "paper-layout", "paper-title", "paper-fields" -> {
                expect(10.0, 20.0)
                expect(100.0, 20.0)
                check(scene.snaps.nearestGeometry(point(800.0, 900.0), .1 / scale) == null)
                if (sample == "paper-title" || sample == "paper-fields") {
                    for (x in listOf(810.0, 1000.0)) {
                        check(scene.snaps.nearestGeometry(point(x, 940.0), .1 / scale) == null)
                        check(scene.snaps.nearestGeometry(point(x, 956.0), .1 / scale) == null)
                    }
                }
                if (sample.endsWith("paper-layout")) {
                    check(scene.snaps.nearestGeometry(point(780.0, 880.0), .1 / scale) == null)
                    check(scene.snaps.nearestGeometry(point(810.0, 950.0), .1 / scale) == null)
                }
                val engine = com.opencadcloud.acadrust.CadEngine
                fun catalog(bytes: ByteArray) = readDraftCatalog(
                    checkNotNull(engine.externalLineCatalog(bytes)).decodeToString(), 0.0, 0.0, 1.0)
                val id = catalog(original).single().handle
                val xy = doubleArrayOf(20.0, 30.0, 150.0, 80.0)
                val edited = checkNotNull(engine.changeExternalLine(original, 4, id, xy, 4))
                check(edited.contentEquals(fixture("$sample-edited")) && catalog(edited).single().handle == id)
                val empty = checkNotNull(engine.changeExternalLine(edited, 5, id, xy, 4))
                check(empty.contentEquals(fixture("$sample-empty")) && catalog(empty).isEmpty())
                val redrawn = checkNotNull(engine.externalLine(empty, xy, 7))
                check(redrawn.contentEquals(fixture("$sample-redrawn")) && catalog(redrawn).size == 1)
                report.putString("sheetWrite", "edit, erase and redraw matched")
            }
            "door-tags", "door-array" -> {
                if (sample == "door-array") {
                    for (x in listOf(58.0, 80.0)) for (y in listOf(10.0, 50.0, 90.0)) {
                        expect(x, y)
                        expect(x, y + 25.0)
                        val tag = point(x - 2.0, y + 1.0)
                        check(scene.snaps.nearest(tag, .5 / scale) == null)
                        check(scene.snaps.nearestGeometry(tag, .5 / scale) == null)
                    }
                    report.putInt("arrayEndpoints", 12)
                }
                expect(10.0, 70.0)
                expect(110.0, 70.0)
                expect(35.0, 10.0)
                expect(80.0, 35.0)
                for (p in listOf(point(11.0, 12.0), point(78.0, 11.0))) {
                    check(scene.snaps.nearest(p, .5 / scale) == null)
                    check(scene.snaps.nearestGeometry(p, .5 / scale) == null)
                }
            }
            "curved-hatch" -> {
                val fills = json.getInt("fillTriangles")
                check(fills > 1076) { "Missing two-vertex boundaries $fills" }
                expect(10.0, 70.0)
                expect(110.0, 70.0)
                expect(24.0, 35.0, SnapMode.CENTER)
                expect(24.0, 10.0, SnapMode.CENTER)
                for (p in listOf(point(110.0, 35.0), point(92.0, 43.0), point(50.0, 60.0),
                    point(17.0, 59.0), point(24.0, 59.0), point(40.0, 53.0))) {
                    check(scene.snaps.nearest(p, .001 / scale) == null)
                    check(scene.snaps.nearestGeometry(p, .001 / scale) == null)
                }
                report.putInt("fillTriangles", fills)
                report.putString("boundaryCenters", "circle 24,35 and ellipse 24,10")
            }
            "linked-hatch" -> {
                check(json.getInt("fillTriangles") > 160)
                expect(50.0, 30.0, SnapMode.CENTER)
                expect(70.0, 40.0, SnapMode.CENTER)
                expect(43.0, 30.0)
                expect(77.0, 40.0)
                report.putInt("fillTriangles", json.getInt("fillTriangles"))
                expect(10.0, 70.0)
                expect(110.0, 70.0)
                expect(10.0, 10.0)
                expect(40.0, 50.0)
                expect(60.0, 20.0, SnapMode.MIDPOINT)
                report.putInt("boundaryPicks", 7)
            }
            "faces", "polyface" -> {
                val fills = json.getInt("fillTriangles")
                check(fills >= 3 && DrawingAccuracy.read(json).missing.isEmpty())
                expect(10.0, 70.0)
                expect(110.0, 70.0)
                expect(60.0, 60.0, SnapMode.MIDPOINT)
                val corners = if (sample == "polyface") {
                    check(fills == 7)
                    listOf(point(60.0, 50.0), point(105.0, 30.0), point(135.0, 52.0))
                } else listOf(point(30.0, 50.0), point(95.0, 50.0), point(30.0, 10.0))
                for (p in corners) {
                    check(scene.snaps.nearest(p, .001 / scale) == null)
                    check(scene.snaps.nearestGeometry(p, .001 / scale) == null)
                }
                report.putInt("fillTriangles", fills)
            }
            "proxy-valid", "ray-valid", "proxy-curves" -> {
                val accuracy = DrawingAccuracy.read(json)
                if (line != null) { expect(0.0, 20.0); expect(40.0, 20.0) }
                val invalid = sample == "proxy-curves"
                val warnings = if (invalid) mapOf("PROXY_empty" to 1, "PROXY_invalid_curve" to 1) else emptyMap()
                check(accuracy.needsReview == invalid && accuracy.missing == warnings) {
                    "Unexpected proxy report ${accuracy.missing}"
                }
                expect(10.0, 10.0, SnapMode.CENTER)
                expect(30.0, 10.0, SnapMode.CENTER)
                expect(35.0, 10.0)
                expect(30.0, 15.0)
                val offset = 5.0 / kotlin.math.sqrt(2.0)
                expect(30.0 - offset, 10.0 - offset, SnapMode.MIDPOINT)
                report.putString("proxyCurves", "Circle and major arc, ${warnings.size} warnings")
            }
            "empty-xref" -> {
                error("Unsupported drawing reached rendering")
            }
            "large-box" -> {
                check(json.getInt("textOutlines") == 1)
                expect(0.0, 0.0)
            }
            "engineering-labels" -> check(json.getInt("textOutlines") == 2)
            "box-frame", "large-ink" -> expect(0.0, 0.0)
            "layer-frame" -> {
                val selection = checkNotNull(hidden)
                val layers = json.drawingLayers()
                check(layers.any { it.id in selection.overrides && it.visible })
                val target = point(1.0, 4.5)
                val radius = .001 / scale
                check(scene.snaps.nearest(target, radius) == null)
                val binding = DraftBinding(android.net.Uri.fromFile(input).toString(),
                    java.security.MessageDigest.getInstance("SHA-256").digest(original).digestHex(), frame)
                val done = CountDownLatch(1)
                var replacement: RendererController.Prepared? = null
                val isolated = object : android.content.ContextWrapper(context) {
                    override fun getApplicationContext() = this
                    override fun getCacheDir() = root
                }
                Handler(Looper.getMainLooper()).post {
                    val variants = LayerScenes(isolated)
                    variants.attach(input, binding, layers, selection, "", scene)
                    variants.select(LayerVisibility()) {
                        replacement = it
                        done.countDown()
                    }
                }
                check(done.await(90, TimeUnit.SECONDS))
                val shown = checkNotNull(replacement) { "Layer swap rejected" }
                check(shown !== scene)
                for ((x, y) in listOf(1.0 to 4.5, 5.0 to 4.5, 0.0 to 3.0)) {
                    val p = point(x, y)
                    val hit = checkNotNull(shown.snaps.nearest(p, radius)) { "Missing point $x $y" }
                    check(hypot(hit.point.x - p.x, hit.point.y - p.y) * scale < 1e-6)
                }
                report.putString("layerFrame", "Default visibility restored with original snap coordinates")
            }
            "clip-inverse", "clip-ink" -> {
                for (x in listOf(1.0, 5.0)) {
                    if (sample == "clip-inverse") expect(x, 4.5)
                    else check(scene.snaps.nearestGeometry(point(x, 4.5), .001 / scale) == null)
                }
                expect(0.0, 3.0)
                expect(6.0, 3.0)
                check(scene.snaps.nearest(point(3.0, 3.0), .001 / scale, SnapOptions()) == null)
                check(scene.snaps.nearestGeometry(point(3.0, 3.0), .001 / scale) == null)
            }
            "clip-paths" -> {
                check(json.getInt("fillTriangles") > 0) { "Missing clipped width strip" }
                expect(3.0, 2.45, SnapMode.MIDPOINT)
                expect(3.0, 3.1)
                expect(3.0, 3.6)
                val nearest = SnapOptions(setOf(SnapMode.NEAREST))
                fun pick(x: Double, y: Double) =
                    scene.snaps.pick(point(x, y), .001 / scale, null, nearest, null)
                val endpoint = SnapOptions(setOf(SnapMode.ENDPOINT))
                check(scene.snaps.nearest(point(3.0, 3.6), .001 / scale, endpoint)?.z == 0.0)
                check(scene.snaps.nearest(point(3.25, 3.6), .001 / scale, endpoint) == null)
                check(scene.snaps.nearest(point(3.25, 3.6), .001 / scale, SnapOptions()) == null)
                val hit = checkNotNull(pick(3.125, 3.6))
                val target = point(3.125, 3.6)
                check(hypot(hit.point.x - target.x, hit.point.y - target.y) * scale < 1e-6)
                check(kotlin.math.abs(checkNotNull(hit.z) - .5) < 1e-5)
                check(kotlin.math.abs(checkNotNull(pick(2.5, 3.6)?.z) + .5) < 1e-5)
                for ((x, y) in listOf(1.5 to 3.2, 4.5 to 3.2, 1.5 to 3.1,
                    3.375 to 3.6, 3.75 to 3.6)) {
                    check(scene.snaps.nearest(point(x, y), .001 / scale) == null)
                    check(pick(x, y) == null)
                }
            }
            "clip-curves" -> {
                expect(3.0, 2.5, SnapMode.CENTER)
                expect(3.0, 3.75, SnapMode.MIDPOINT)
                expect(3.0, 3.0)
                expect(3.75, 3.375, SnapMode.MIDPOINT)
                expect(2.25, 3.0, SnapMode.CENTER)
                val nearest = SnapOptions(setOf(SnapMode.NEAREST))
                fun curveAt(x: Double, y: Double) =
                    scene.snaps.pick(point(x, y), .001 / scale, null, nearest, null)
                checkNotNull(curveAt(2.75, 3.0))
                for ((x, y) in listOf(1.75 to 2.5, 4.25 to 2.5, 4.5 to 3.0,
                    1.75 to 3.0, 3.0 to 2.2, 3.125 to 2.2)) {
                    check(scene.snaps.nearest(point(x, y), .001 / scale) == null)
                    check(curveAt(x, y) == null)
                }
            }
            "shallow-paths" -> {
                check(json.getInt("segments") == 51 && json.getInt("fillTriangles") == 32)
                val mid = SnapOptions(setOf(SnapMode.MIDPOINT))
                val normal = SnapOptions(setOf(SnapMode.PERPENDICULAR))
                for ((y, offset) in listOf(10.0 to -.25, 30.0 to .25, 50.0 to -.25)) {
                    expect(0.0, y)
                    expect(100.0, y)
                    val p = point(50.0, y + offset)
                    val hit = checkNotNull(scene.snaps.nearest(p, .001 / scale, mid))
                    check(hit.z == 3.0 && hypot(hit.point.x - p.x, hit.point.y - p.y) * scale < 1e-7)
                    check(scene.snaps.nearest(point(50.0, y), .001 / scale, mid) == null)
                    val foot = checkNotNull(scene.snaps.pick(p, .001 / scale, null, normal, point(50.0, y + 2)))
                    check(foot.kind == 8 && hypot(foot.point.x - p.x, foot.point.y - p.y) * scale < 1e-7)
                }
                report.putString("shallowPicks", "Signed and tapered midpoints and normals")
            }
            "curve-array", "curve-array-excess" -> {
                val fits = sample == "curve-array"
                // Each reader may share a different subset of block geometry.
                val segments = json.getInt("segments") + json.getInt("sharedBlockSegments")
                report.putInt("segments", segments)
                check(segments == if (fits) 65345 else 65614) { "Segments $segments" }
                val x = if (fits) 220.0 else 10.0
                val y = if (fits) 110.0 else 120.0
                expect(x, y, SnapMode.CENTER)
                expect(x + 3, y - 1)
                expect(x + 4, y)
                expect(x + 8, y)
                expect(x + 6, y + 1)
                if (fits) expect(30.0, 20.0)
            }
            "dense-poly", "dense-poly-excess" -> {
                val arcs = if (sample == "dense-poly") 179 else 180
                val lines = json.getInt("segments")
                val fills = json.getInt("fillTriangles")
                report.putInt("segments", lines)
                report.putInt("fillTriangles", fills)
                check(lines == 17089 + 89 * arcs && fills == 7 + 180 * arcs) { "Geometry $lines $fills" }
                expect(119.0, 1.0, SnapMode.MIDPOINT)
                expect(124.0, 1.0, SnapMode.MIDPOINT)
                expect(55.0, 13.0, SnapMode.MIDPOINT)
                expect(69.0, 27.0, SnapMode.MIDPOINT)
                expect(94.0, 30.0)
            }
            "dense-budget", "dense-excess" -> {
                val segments = json.getInt("segments")
                report.putInt("segments", segments)
                check(segments == if (sample == "dense-budget") 65280 else 65537) { "Segments $segments" }
                expect(250.0, 398.0, SnapMode.CENTER)
                expect(255.0, 505.0)
                expect(256.0, 506.0)
                expect(262.0, 506.0)
                expect(260.0, 507.0)
            }
            "survey-path", "survey-measure", "survey-box", "survey-ink", "survey-view" -> {
                check(drawing.length() > DecoderMemory.EXTERNAL_IMPORT_BYTES)
                val addedLine = sample == "survey-view" && !inspect
                if (addedLine) expect(160.0, 160.0)
                check(json.getInt("segments") == 1600 * 107 + (if (addedLine) 1 else 0)) { "Segments: ${json.getInt("segments")}" }
                expect(0.0, 0.0)
                expect(80.0, 80.0)
                expect(156.0, 156.0)
                report.putInt("surveySegments", json.getInt("segments"))
            }
            "plinegen" -> expect(50.0, 55.0)
            "block-continuous", "block-midpoints" -> expect(30.0, 20.0, SnapMode.CENTER)
            "block-curves", "continuous-curves" -> {
                expect(19.0, 22.0)
                expect(16.0, 22.0)
                expect(17.5, 16.0)
                expect(17.5, 20.0)
                expect(15.0, 21.0)
                expect(18.0, 21.5)
                expect(22.0, 20.0, SnapMode.CENTER)
            }
            "block-labels", "block-aligned", "block-fitted", "block-mirrored" -> {
                val count = if (sample == "block-labels") 22 else 23
                check(json.getInt("textOutlines") == count) { "Missing labels" }
                report.putInt("textOutlines", count)
                expect(30.0, 20.0, SnapMode.CENTER)
                for (x in listOf(14.5, 17.5)) {
                    check(scene.snaps.nearest(point(x, 21.0), 1.5 / scale) == null)
                    check(scene.snaps.nearestGeometry(point(x, 21.0), 1.5 / scale) == null)
                }
            }
            else -> {
                val xy = checkNotNull(line).split(' ').map(String::toDouble)
                expect(xy[0], xy[1])
                expect(xy[2], xy[3])
            }
        }
        check(input.readBytes().contentEquals(original))
        report.putString("sample", sample)
        report.putString("reader", json.getString("dwgReader"))
        report.putString("decoderPeak", json.optString("nativePeakKb"))
    } finally {
        verifier.shutdownNow()
        root.deleteRecursively()
    }
}

internal fun decodeFixture(context: Context, input: File, output: File, spec: String = "", planKey: String? = null, tryExternal: Boolean = true,
                           packetWriter: ModelPackets.Job? = null,
                           packetReader: ModelPackets.Job? = null): JSONObject {
    val broker = DecodeFileBroker(context, input, output)
    val ready = CountDownLatch(1)
    val metadata = StringBuilder()
    var result: String? = null
    var problem: String? = null
    val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
        override fun onReceiveResult(code: Int, data: Bundle?) {
            when (code) {
                5 -> metadata.append(data?.getString("layers").orEmpty())
                1, 2 -> {
                    result = data?.getString("json")
                    problem = data?.getString("error")
                    ready.countDown()
                }
            }
        }
    }
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            try {
                Messenger(binder).send(Message.obtain().apply {
                    data = Bundle().apply {
                        putBoolean("tryExternalReader", tryExternal)
                        if (planKey != null) putString("trustedPlan", planKey)
                        packetWriter?.let { putBinder("modelWriter", it) }
                        packetReader?.let { putBinder("modelReader", it) }
                        putString("input", input.path)
                        putString("output", output.path)
                        putString("layerOverrides", "ordered:$spec")
                        putBinder("files", broker)
                        putParcelable("receiver", receiver)
                    }
                })
            } catch (e: RemoteException) {
                problem = e.message
                ready.countDown()
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = ready.countDown()
    }
    check(context.bindService(Intent(context, DecodeService::class.java), connection, Context.BIND_AUTO_CREATE))
    try {
        check(ready.await(130, TimeUnit.SECONDS) && !broker.storageFull)
        val json = JSONObject(checkNotNull(result) { problem ?: "Decoder stopped" })
        check(!json.has("error")) { json.optString("error") }
        if (metadata.isNotEmpty()) {
            val layers = JSONObject(metadata.toString())
            for (key in listOf("layers", "gpuMaterials", "gpuMasks")) {
                layers.opt(key)?.let { json.put(key, it) }
            }
        }
        return json.put("layerSpec", spec).put("layerFormat", GpuLayers.FORMAT)
    } finally {
        context.unbindService(connection)
    }
}
