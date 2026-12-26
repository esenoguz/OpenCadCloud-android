package com.opencadcloud.bench

import android.app.Activity
import android.app.Instrumentation
import android.content.ContextWrapper
import android.net.Uri
import org.json.JSONObject
import org.json.JSONArray
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.provider.DocumentsContract
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Device-only checks use synthetic payloads in a unique directory, never real drawings. */
class DrawingDeviceChecks : Instrumentation() {
    private var pointProbe: String? = null
    private var keepSyntheticPenSample = false
    private var mtextLanguages: String? = null
    private var penRoundTrip = false
    private var coordinateRoundTrip = false
    private var textRoundTrip = false
    private var dimensionRoundTrip = false
    private var cloudOnly = false
    private var phoneHandover = false
    private var photoDigest: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        photoDigest = arguments?.getString("photoDigest")
        cloudOnly = arguments?.getString("cloudOnly") == "true"
        phoneHandover = arguments?.getString("phoneHandover") == "true"
        pointProbe = arguments?.getString("pointProbe")
        keepSyntheticPenSample = arguments?.getString("keepPenSample") == "true"
        mtextLanguages = arguments?.getString("mtextLanguages")
        penRoundTrip = arguments?.getString("penRoundTrip") == "true"
        coordinateRoundTrip = arguments?.getString("coordinateRoundTrip") == "true"
        textRoundTrip = arguments?.getString("textRoundTrip") == "true"
        dimensionRoundTrip = arguments?.getString("dimensionRoundTrip") == "true"
        start()
    }

    // Opt-in, read-only Cloud check for a known test fixture in a signed-in test build.
    private fun verifyPhotoCache(digest: String): String {
        require(digest.matches(Regex("[a-f0-9]{64}")))
        val c = targetContext
        val client = GatewayClient(CLOUD_ORIGIN)
        client.restoreSession(requireNotNull(CloudSessionStore(c).load()))
        val owner = client.accountId
        fun matches(item: DrawingPhoto): Boolean {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            File(item.path).inputStream().use { stream ->
                val b = ByteArray(65536)
                while (true) {
                    val count = stream.read(b)
                    if (count <= 0) break
                    hash.update(b, 0, count)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it) } == digest
        }
        val (link, original) = DrawingSync(c).photoLinks(owner).mapNotNull { (uri, link) ->
            val pins = DrawingPhotoStore(c, client.base + "/" + owner, uri).list()
            pins.firstOrNull(::matches)?.let { link to it }
        }.single()
        val tmp = java.nio.file.Files.createTempDirectory(c.cacheDir.toPath(), "photo-check").toFile()
        try {
            fun cache() = DrawingPhotoStore(tmp, "test", "fresh", { error("read only") }, { file ->
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }
                requireNotNull(android.graphics.BitmapFactory.decodeFile(file.path, opts)).recycle()
            })
            check(cache().all().isEmpty())
            val transport = client.photoTransport()
            check(syncDrawingPhotos(cache(), transport, link.first, link.second, tmp) { true })
            val offline = cache().list()
            val downloaded = offline.single { it.id == original.id }
            check(matches(downloaded) && downloaded.angle == original.angle &&
                downloaded.x == original.x && downloaded.y == original.y && !downloaded.dirty)
            return "PASS empty cache, offline reopen, SHA-256, XY, direction, photos=" + offline.size
        } finally {
            tmp.deleteRecursively()
        }
    }

    override fun onStart() {
        val result = Bundle()
        val status = try {
            photoDigest?.let { digest ->
                result.putString("stream", verifyPhotoCache(digest))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (phoneHandover) {
                val handover = PhoneHandover(this)
                checkCloudTransfers(targetContext, handover)
                result.putString("stream", handover.report())
                finish(Activity.RESULT_OK, result)
                return
            }
            if (cloudOnly) {
                checkCloudTransfers(targetContext)
                result.putString("stream", "PASS cloud transfers including Wi-Fi-only DWG, linked Issue and attachment")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (penRoundTrip || coordinateRoundTrip || textRoundTrip || dimensionRoundTrip) {
                val assets = context.assets.list("writer-checks").orEmpty().filter { it.endsWith(".dwg") }
                check(assets.isNotEmpty())
                val reports = assets.map { asset ->
                    runCatching { checkDrawingRoundTrip(asset); "PASS $asset" }.getOrElse { "$asset $it" }
                }
                result.putString("stream", reports.joinToString("\n"))
                finish(if (reports.all { it.startsWith("PASS") }) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
                return
            }
            mtextLanguages?.let { mode ->
                result.putString("stream", MTextLanguageCheck(this, mode).run())
                finish(Activity.RESULT_OK, result)
                return
            }
            providerRoundTrip()
            accountIsolation()
            draftMigration()
            checkMappedGrid()
            pointProbe?.let(::checkPointScene)
            checkCloudTransfers(targetContext)
            viewerLifecycle()
            val versions = context.assets.list("writer-checks").orEmpty()
                .filter { it.matches(Regex("AC[0-9]{4}[.]dwg")) }
            val failures = versions.mapNotNull { version ->
                runCatching { checkWriter(version) }.exceptionOrNull()?.let { "$version ${it.message}" }
            }
            check(failures.isEmpty()) { failures.joinToString() }
            result.putString("stream", "PASS provider publication, conflict, recovery, offline ownership, version, cloud transport, language switching and activity lifecycle" +
                if (versions.isEmpty()) "" else " and batch parity " + versions.joinToString())
            Activity.RESULT_OK
        } catch (failure: Throwable) {
            result.putString("stream", failure.stackTraceToString())
            Activity.RESULT_CANCELED
        }
        finish(status, result)
    }

    private fun checkMappedGrid() {
        val bytes = java.nio.ByteBuffer.allocateDirect(264)
        bytes.position(4)
        val ids = bytes.asIntBuffer()
        for (i in 0 until 65) ids.put(i, 64 - i)
        val view = ids.asReadOnlyBuffer()
        check(SnapGridValidation.valid(view))
        for (invalid in listOf(-1, 65, 64, Int.MAX_VALUE)) {
            ids.put(64, invalid)
            check(!SnapGridValidation.valid(view))
        }
    }

    // Optional SHA-256 of an already opened one-node DWG at (100, 200, 37).
    // Read the decoder's committed sections, including its packed spatial index.
    private fun checkPointScene(digest: String) {
        require(digest.matches(Regex("[a-f0-9]{64}")))
        val key = java.security.MessageDigest.getInstance("SHA-256")
            .digest(digest.toByteArray()).digestHex()
        val parent = File(targetContext.noBackupFilesDir, "drawing-scenes")
        val root = parent.listFiles().orEmpty().single { File(it, "$key.occ").isFile }
        val directory = SceneDirectory(root, key)
        val metadata = JSONObject(checkNotNull(directory.read { true }))
        check(metadata.getDouble("modelOriginX") == 100.0 && metadata.getDouble("modelOriginY") == 200.0)
        val points = File(root, "$key.scene.snap")
        val index = SnapIndex.read(points, directory.readTree())
        val center = MeasurePoint(0.0, 0.0)
        val node = checkNotNull(index.nearest(center, 0.001, SnapOptions(setOf(SnapMode.NODE))))
        check(node.kind == 7 && node.point == center && node.z == 37.0)
        check(index.nearest(center, 0.001) == null)
        android.util.Log.i("PointProbe", "node=(100,200,37) gridHit=${index.gridHit}")
    }

    private fun draftMigration() {
        val prefix = "draft-check-${UUID.randomUUID()}"
        val stores = mutableSetOf<String>()
        val sandbox = object : ContextWrapper(targetContext) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
        }
        try {
            val binding = DraftBinding("file:///legacy.dwg", "before", "10:20:30")
            val items = List(257) { index ->
                MarkupDraft(MeasurePoint(0.0, 0.0), MeasurePoint(1.0, 1.0), "Note $index", 1)
            }
            val array = JSONArray()
            items.forEach { array.put(DraftSession.markup(it)) }
            val raw = DraftSession.wrap(binding, JSONObject().put("pending", array))
            val key = java.security.MessageDigest.getInstance("SHA-256")
                .digest((binding.uri + "\nmarkup").toByteArray()).digestHex()
            val legacy = sandbox.getSharedPreferences("drawing-drafts", 0)
            check(legacy.edit().putString(key, raw).commit())
            fun open(doc: DraftBinding) = DraftJournal(sandbox, doc, "markup")
            fun pending(doc: DraftBinding) = DraftSession.pendingMarkups(open(doc).restore())
            check(pending(binding) == items)
            open(binding).prepareCommit("after", items.take(256))
            // Re-open before and after publishing the candidate, without UI acknowledgement.
            check(legacy.getString(key, null) == raw)
            check(legacy.edit().remove(key).commit())
            check(pending(binding) == items)
            val published = binding.copy(revision = "after")
            check(pending(published) == items.takeLast(1))
            val copy = published.copy(uri = "file:///independent.dwg")
            check(pending(copy).isEmpty())
            open(published).copyTo(copy.uri)
            check(pending(copy) == items.takeLast(1))
            check(pending(copy.copy(frame = "different")).isEmpty())
            check(pending(published) == items.takeLast(1))
            val ink = binding.copy(uri = "file:///unrelated.dwg")
            val unfinished = JSONObject().put("note", "Pending").put("points", JSONArray("[[1,1],[2,2]]"))
            val journal = DraftJournal(sandbox, ink, "markup")
            journal.write(unfinished)
            journal.prepareCurrentCommit("edited", DraftMutation.MARKUP, 12L)
            val edited = DraftJournal(sandbox, ink.copy(revision = "edited"), "markup")
            val preserved = checkNotNull(edited.restore())
            check(preserved.getString("note") == "Pending")
            check(preserved.getJSONArray("points").length() == 2)
            edited.prepareCurrentCommit("saved", DraftMutation.MARKUP, 0L)
            val consumed = DraftJournal(sandbox, ink.copy(revision = "saved"), "markup").restore()
            check(consumed?.has("note") != true && consumed?.has("points") != true)
        } finally {
            stores.forEach { targetContext.deleteSharedPreferences(it) }
        }
    }

    private fun accountIsolation() {
        val prefix = "owner-check-${UUID.randomUUID()}"
        val root = File(targetContext.cacheDir, prefix)
        val stores = mutableSetOf<String>()
        val sandbox = object : ContextWrapper(targetContext) {
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
        }
        check(root.mkdirs())
        try {
            val prior = AppLanguage.selected
            try {
                AppLanguage.initialize(sandbox)
                check(AppLanguage.choices.size >= 36)
                for (language in AppLanguage.choices) {
                    AppLanguage.select(sandbox, language.code)
                    check(AppLanguage.code == language.code)
                    val expected = JSONObject(sandbox.assets.open("locales/${language.code}.json")
                        .bufferedReader().use { it.readText() })
                    for (key in listOf("Depolama yönetimi", "Çizim doğruluğu", "Taslaklar")) {
                        check(AppLanguage.text(key) == expected.getString(key)) { language.code }
                    }
                }
            } finally {
                AppLanguage.select(sandbox, prior)
            }
            val client = GatewayClient("https://example.invalid") { error("Unexpected network") }
            val sessions = CloudSessionStore(sandbox)
            fun switchTo(account: String) {
                val data = JSONObject().put("base", client.base).put("account", account)
                    .put("cookies", JSONArray()).put("csrf", "")
                    .put("expires", System.currentTimeMillis() + 600000).toString()
                sessions.save(data)
                client.restoreSession(data, offline = true)
            }
            val sync = DrawingSync(sandbox, scheduleWork = {}, networkAllowed = { false })
            val access = DocumentAccess(sandbox)
            switchTo("a")
            val input = File(root, "local.dwg").apply { writeText("AC1027-original") }
            val cloud = CloudDrawing("file", "v3", "test.dwg", input.length(), 3, 1000L, "child")
            val original = sync.bind(client, "project", cloud, input, "child")
            check(sync.files("a", "project", "child").single() == cloud)
            val alias = Uri.fromFile(input.copyTo(File(root, "recent-drawings/history/copy.dwg")))
            check(sandbox.getSharedPreferences("drawing-origins", 0).edit()
                .putString(alias.toString(), original.toString()).commit())
            check(access.resolve(alias) == original)
            switchTo("b")
            check(sync.files("a", "project", "child").isEmpty())
            check(access.resolve(alias) == null && access.resolve(original) == null)
            switchTo("a")
            sync.stopOffline("project", "file")
            check(access.snapshot()(original))
            val destination = CloudDestination("project", "child", "a", approved = cloud)
            val local = Uri.fromFile(input)
            fun queue(target: CloudDestination) = sync.enqueue(local, cloud.name, destination = target)
            check(runCatching { queue(destination.copy(owner = "b")) }.isFailure)
            check(runCatching { queue(destination.copy(folder = "other")) }.isFailure)
            check(runCatching { queue(destination.copy(newName = "extra.dwg")) }.isFailure)
            queue(destination)
            val links = File(root, "drawing-sync/links.json")
            val approved = JSONArray(links.readText()).getJSONObject(0).uploadMetadata()
            check(approved.getString("baseVersion") == cloud.version)
            check(approved.getString("fileId") == cloud.id)
            check(runCatching { queue(destination) }.isFailure)
            val duplicate = Uri.fromFile(input.copyTo(File(root, "copy.dwg")))
            sync.enqueue(duplicate, cloud.name,
                destination = destination.copy(approved = null, newName = "extra.dwg"))
            val renamed = JSONArray(links.readText()).getJSONObject(1).uploadMetadata()
            check(renamed.getString("name") == "extra.dwg")
            check(!renamed.has("fileId") && !renamed.has("baseVersion"))
            sessions.clear()
            check(!access.snapshot()(original) && access.resolve(alias) == null)
            check(access.resolve(Uri.fromFile(input)) != null)
        } finally {
            stores.forEach { targetContext.deleteSharedPreferences(it) }
            root.deleteRecursively()
        }
    }

    private fun checkDrawingRoundTrip(asset: String) {
        val writer = MarkupWriter(targetContext)
        val executor = Executors.newSingleThreadExecutor()
        val root = File(targetContext.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
        val binding = DraftBinding("test", "v1", "0:0:1")
        val source = File(root, "fixture.dwg")
        fun step(label: String, list: Boolean = false, action: (File, (String?) -> Unit) -> Unit): File {
            val dir = File(root, label)
            check(dir.mkdir())
            source.copyTo(File(dir, "input.dwg"))
            val result = CompletableFuture<String?>()
            runOnMainSync { action(dir) { result.complete(it) } }
            val error = result.get(90, TimeUnit.SECONDS)
            check(error == null) { "$label $error" }
            if (list) return File(dir, "markups.json")
            return File(dir, "output.dwg").copyTo(source, overwrite = true)
        }
        fun batch(label: String, items: List<MarkupWrite>) {
            val packet = MarkupBatchPacket.encode(asset.take(6), true, items)
            step(label) { dir, done -> writer.batch(dir, items, true, packet, executor, done = done) }
        }
        fun pens(label: String): List<SavedPen> {
            val json = step(label, true, writer::pens).readText()
            val rows = JSONArray(json)
            val handles = (0 until rows.length()).map { rows.getJSONObject(it).getLong("handle") }.toSet()
            return savedPens(json, handles, emptyList(), 0.0, 0.0, 1.0)
        }
        try {
            check(root.mkdirs())
            context.assets.open("writer-checks/$asset").use { input -> source.outputStream().use { input.copyTo(it) } }
            if (dimensionRoundTrip) {
                fun catalog(label: String): Map<Long, DraftCommand> {
                    val signature = source.inputStream().use { it.readNBytes(6) }
                    check(String(signature, Charsets.US_ASCII) == asset.take(6))
                    val json = step(label, true, writer::drawings).readText()
                    val entries = readDraftCatalog(json, 0.0, 0.0, 1.0)
                    return entries.associate { it.handle to it.command }.also { check(it.size == entries.size) }
                }
                val expected = catalog("dimension-original").toMutableMap()
                fun change(label: String, command: DraftCommand): DraftCommand {
                    step(label) { dir, done ->
                        writer.drawing(dir, command.payload(0.0, 0.0, 1.0), command.color, done,
                            command.handle, command.delete)
                    }
                    val actual = catalog("read-$label")
                    val saved = if (command.handle != 0L) command
                        else command.copy(handle = (actual.keys - expected.keys).single())
                    if (saved.delete) expected.remove(saved.handle) else expected[saved.handle] = saved
                    check(actual == expected) { "Dimension mismatch after $label" }
                    return saved
                }
                val linear = DraftCommand(DraftTool.LINEAR,
                    listOf(MeasurePoint(10.0, 20.0), MeasurePoint(50.0, 50.0)), color = 1, textHeight = 2.0)
                val first = change("linear", linear)
                val last = change("aligned", linear.copy(tool = DraftTool.ALIGNED))
                for (dimension in listOf(first, last)) {
                    val moved = dimension.copy(color = 3,
                        points = listOf(MeasurePoint(11.0, 15.0), MeasurePoint(31.0, 75.0)))
                    change("move-${dimension.tool}", moved)
                    change("delete-${dimension.tool}", moved.copy(delete = true))
                }
                if (!textRoundTrip && !coordinateRoundTrip && !penRoundTrip) return
            }
            if (textRoundTrip) {
                fun catalog(label: String): Map<String, MarkupEntry> {
                    val signature = source.inputStream().use { it.readNBytes(6) }
                    check(String(signature, Charsets.US_ASCII) == asset.take(6))
                    val json = step(label, true, writer::list).readText()
                    val entries = readMarkupCatalog(json, 0.0, 0.0, 1.0)
                    return entries.associateBy { it.handle }.also { check(it.size == entries.size) }
                }
                val before = catalog("text-original")
                val text = MarkupDraft(MeasurePoint(20.0, 30.0), MeasurePoint(70.0, 20.0), "First", 1, true)
                val other = text.moveBy(80.0, 1.0).copy(note = "Second")
                batch("text-add", listOf(text, other).flatMap { it.drawingWrites(0.0, 0.0, 1.0) })
                val added = catalog("text-added")
                val newEntries = (added - before.keys).values
                check(newEntries.size == 2 && newEntries.all { it.mtext })
                val rect = doubleArrayOf(22.0, 31.0, 58.0, 17.0)
                val note = "Ölçü İstanbul\n新しい"
                val expected = added.toMutableMap()
                for (draft in listOf(text, other)) {
                    val entry = newEntries.single { it.note == draft.note }
                    val handle = entry.handle.toLong(16)
                    step("edit-$handle") { dir, done -> writer.change(dir, rect, note, handle, false, 3, done) }
                    expected[entry.handle] = entry.copy(note = note, rect = rect.toList(), color = 3,
                        bounds = MeasurePoint(22.0, 31.0) to MeasurePoint(80.0, 48.0))
                    check(catalog("edited-$handle") == expected) { "Text update failed for $handle" }
                    step("delete-$handle") { dir, done -> writer.change(dir, rect, "", handle, true, 3, done) }
                    expected.remove(entry.handle)
                    check(catalog("deleted-$handle") == expected) { "Text deletion failed for $handle" }
                }
                check(expected == before)
                if (!coordinateRoundTrip && !penRoundTrip) return
            }
            if (coordinateRoundTrip) {
                val rows = listOf(MeasurePoint(1.25, 2.75, 12.5), MeasurePoint(3.5, 4.875), MeasurePoint(0.0, -6.5, 0.0))
                val xyz = CoordinateTable(binding, MeasurePoint(100.0, 200.0), 2.5, rows, hasZ = true)
                val xy = xyz.copy(rows = rows.map { it.copy(z = null) }, hasZ = false)
                fun readTables(label: String): Map<Long, CoordinateTable> {
                    val signature = ByteArray(6)
                    source.inputStream().use { java.io.DataInputStream(it).readFully(signature) }
                    check(String(signature, Charsets.US_ASCII) == asset.take(6))
                    val catalog = step("read-$label", true, writer::coordinates)
                    val tables = coordinateCatalog(catalog.readText(), binding)
                    return tables.associateBy { it.handle }.also { check(it.size == tables.size) }
                }
                val expected = readTables("original").toMutableMap()
                fun change(label: String, table: CoordinateTable): CoordinateTable {
                    step(label) { dir, done ->
                        writer.drawing(dir, table.payload(binding), 7, done, table.handle, table.delete)
                    }
                    val actual = readTables(label)
                    val handle = if (table.handle == 0L) (actual.keys - expected.keys).single() else table.handle
                    if (table.delete) expected.remove(handle) else expected[handle] = table.copy(handle = handle)
                    check(actual == expected) { "$label changed the coordinate catalog: $actual" }
                    return table.copy(handle = handle)
                }
                val first = change("xy", xy)
                val last = change("xyz", xyz)
                val moved = change("edit-middle", first.copy(origin = MeasurePoint(-50.0, 85.0), height = 3.0))
                val reordered = change("edit-tail", last.copy(rows = rows.reversed()))
                change("delete-middle", moved.copy(delete = true))
                change("delete-tail", reordered.copy(delete = true))
                change("append-after-delete", xy)
                if (!penRoundTrip) return
            }
            // Owner fixtures may already contain both native polylines and earlier pen ink.
            val baseline = pens("before-ink").associate { it.handle to (it.ink to (it.removal != null)) }
            fun addedPens(label: String): List<SavedPen> {
                val all = pens(label)
                val prior = all.filter { it.handle in baseline }
                    .associate { it.handle to (it.ink to (it.removal != null)) }
                check(prior == baseline) { "Pre-existing ink changed after $label" }
                return all.filterNot { it.handle in baseline }
            }
            val line = PenStroke(1, listOf(MeasurePoint(0.0, 0.0), MeasurePoint(8.0, 0.0)), 70)
            val pressure = PenStroke(3, line.points.map { it.copy(y = 4.0) }, 100, listOf(.2, .8))
            batch("ink", penWrites(binding, listOf(line, pressure)))
            val saved = addedPens("read")
            check(saved.size == 2 && saved.all { it.removal != null }) { "Ownership mismatch $saved" }
            val edit = PenEdits().erase(saved, listOf(MeasurePoint(4.0, -2.0), MeasurePoint(4.0, 6.0)), 1.0)
            check(edit.erased.size == 2 && edit.strokes.size == 4)
            batch("cut", edit.writes(binding, saved))
            val parts = addedPens("after")
            check(parts.size == 4 && parts.all { it.removal != null }) { "Pieces mismatch $parts" }
            check(parts.count { it.ink.widths != null } == 2)
            if (asset == "AC1027.dwg") {
                batch("text", MarkupDraft(MeasurePoint(20.0, 20.0), MeasurePoint(30.0, 30.0),
                    "Sample", 1, true).drawingWrites(0.0, 0.0, 1.0))
                step("cloud") { dir, done -> writer.run(dir, doubleArrayOf(1.0, 2.0, 12.0, 8.0), "Sample", 1, done) }
                step("table") { dir, done -> writer.drawing(dir, "7 0 1 2 0 0 1 2\n", 7, done) }
                step("dimension") { dir, done -> writer.drawing(dir, "3 0 1 3 0 0 8 0 4 2\n", 7, done) }
                check(addedPens("final").size == 4)
                if (keepSyntheticPenSample) source.copyTo(File(checkNotNull(targetContext.externalCacheDir),
                    "pen-layer-check.dwg"), overwrite = true)
            }
            val erased = PenEdits().erase(parts, listOf(MeasurePoint(4.0, 2.0)), 20.0)
            check(erased.erased.size == 4 && erased.strokes.isEmpty())
            batch("erase-all", erased.writes(binding, parts))
            check(addedPens("after-erase").isEmpty())
        } finally {
            executor.shutdown()
            root.deleteRecursively()
        }
    }

    /** Optional test assets, never packaged with the viewer. */
    private fun checkWriter(asset: String) {
        val writer = MarkupWriter(targetContext)
        val executor = Executors.newSingleThreadExecutor()
        fun await(expectFailure: Boolean = false, action: ((String?) -> Unit) -> Unit) {
            val result = CompletableFuture<String?>()
            runOnMainSync { action { result.complete(it) } }
            val error = result.get(120, TimeUnit.SECONDS)
            check((error != null) == expectFailure) { "$asset expected rejection=$expectFailure, result=$error" }
        }
        val items = listOf(
            MarkupWrite(doubleArrayOf(1.0, 2.0, 12.0, 8.0), "First", 1),
            MarkupWrite(doubleArrayOf(20.0, 4.0, 10.0, 9.0), "Second", 3),
        )
        fun readBack(packet: ByteArray?): List<MarkupEntry> {
            val folder = File(targetContext.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
            check(folder.mkdirs())
            try {
                val input = File(folder, "input.dwg")
                context.assets.open("writer-checks/$asset").use { src ->
                    input.outputStream().use { src.copyTo(it) }
                }
                val before = CadTextGlyphs.sha256(input)
                val output = File(folder, "output.dwg")
                if (packet != null) {
                    // The second record is truncated. Even the first record must not be published.
                    await(expectFailure = true) {
                        writer.batch(folder, items, false, packet.copyOf(packet.size - 1), executor,
                            allowSerialFallback = false, done = it)
                    }
                    check(CadTextGlyphs.sha256(input) == before)
                    check(!output.exists() && DrawingRecovery.candidate(folder, false) == null)
                }
                await { writer.batch(folder, items, false, packet, executor, allowSerialFallback = false, done = it) }
                check(CadTextGlyphs.sha256(input) == before)
                if (packet != null) checkInterruptedPublication(folder, input, output, before)
                output.copyTo(input, overwrite = true)
                await { writer.list(folder, it) }
                val text = File(folder, "markups.json").readText()
                val entries = readMarkupCatalog(text, 0.0, 0.0, 1.0)
                check(entries.map { it.handle }.toSet().size == entries.size)
                for (item in items) {
                    val entry = checkNotNull(entries.singleOrNull { it.note == item.note }) {
                        "$asset batch=${packet != null} missing ${item.note}, found ${entries.size} entries"
                    }
                    check(entry.color == item.color && entry.rect == item.rect.toList()) {
                        "$asset incorrect annotation style or position"
                    }
                }
                if (packet != null) {
                    val edit = entries.single { it.note == "First" }
                    val next = File(folder, "edit")
                    check(next.mkdir())
                    val copy = input.copyTo(File(next, "input.dwg"))
                    await { writer.change(next, edit.rect.toDoubleArray(), "Updated",
                        edit.handle.toLong(16), false, edit.color, it) }
                    File(next, "output.dwg").copyTo(copy, overwrite = true)
                    await { writer.list(next, it) }
                    val updated = readMarkupCatalog(File(next, "markups.json").readText(), 0.0, 0.0, 1.0)
                    check(updated.any { it.note == "Updated" && it.handle == edit.handle })
                    check(updated.any { it.note == "Second" })
                }
                // Separate saves allocate fresh handles and creation times.
                return entries.map { it.copy(handle = "", createdAt = 0) }.sortedBy { it.note }
            } finally {
                folder.deleteRecursively()
            }
        }
        try {
            val packet = checkNotNull(MarkupBatchPacket.encode(asset.take(6), false, items))
            val serial = readBack(null)
            val batched = readBack(packet)
            check(batched == serial) { "$asset annotation lists differ" }
            val widths = penWidths + 40 // Include a legacy draft.
            val strokes = widths.indices.map { index ->
                val color = if (index % 2 == 0) 1 else 3
                DraftCommand(DraftTool.POLYLINE, listOf(
                    MeasurePoint(11.0, index + 1.0), MeasurePoint(13.0, 5.0),
                    MeasurePoint(19.0, 8.0)), color = color)
            }
            val pressureStroke = PenStroke(1, listOf(MeasurePoint(0.0, 25.0), MeasurePoint(10.0, 25.0),
                MeasurePoint(20.0, 25.0)), 100, listOf(.25, 3.0, .25))
            val writes = strokes.mapIndexed { index, stroke ->
                MarkupWrite(doubleArrayOf(0.0, 0.0, 1.0, 1.0),
                    stroke.payload(0.0, 0.0, 1.0) + "PEN ${widths[index]}", stroke.color)
            } + penWrites(DraftBinding("test", "v1", "0:0:1"), listOf(pressureStroke))
            for (batch in listOf(false, true)) {
                val folder = File(targetContext.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
                check(folder.mkdirs())
                try {
                    val input = File(folder, "input.dwg")
                    context.assets.open("writer-checks/$asset").use { src ->
                        input.outputStream().use { src.copyTo(it) }
                    }
                    val pen = if (batch) checkNotNull(MarkupBatchPacket.encode(asset.take(6), true, writes)) else null
                    await { writer.batch(folder, writes, true, pen, executor, allowSerialFallback = false, done = it) }
                    File(folder, "output.dwg").copyTo(input, overwrite = true)
                    await { writer.drawings(folder, it) }
                    val rows = readDraftCatalog(File(folder, "markups.json").readText(), 0.0, 0.0, 1.0)
                    // The simple editor cannot preserve per-vertex widths on replacement.
                    // Never offer a tapered stroke as a plain editable centerline.
                    check(rows.none { it.command.points == pressureStroke.points }) { "Unsafe pressure edit" }
                    if (keepSyntheticPenSample) {
                        input.copyTo(File(checkNotNull(targetContext.externalCacheDir), "pressure-$batch-$asset"), overwrite = true)
                    }
                    await { writer.pens(folder, it) }
                    val pens = JSONArray(File(folder, "markups.json").readText())
                    for (stroke in strokes) {
                        check((0 until pens.length()).any { index ->
                            val row = pens.getJSONObject(index)
                            row.getInt("marked") == 1 && row.getInt("color") == stroke.color &&
                                DraftSession.points(row.getJSONArray("points")) == stroke.points
                        }) { "Pen geometry mismatch batch=$batch" }
                    }
                } finally {
                    folder.deleteRecursively()
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    /** Stop after writing the journal, before replacing the target. Reopen from disk. */
    private fun checkInterruptedPublication(folder: File, input: File, output: File, before: String) {
        val sandbox = object : ContextWrapper(targetContext) {
            override fun getFilesDir() = File(folder, "restored")
            override fun getApplicationContext() = this
        }
        val digest = CadTextGlyphs.sha256(output)
        try {
            DrawingRecovery.prepare(output, Uri.fromFile(input), digest)
            check(DrawingRecovery.candidate(folder, false) == null)
        } finally {
            DrawingRecovery.finish(folder)
        }
        val pending = checkNotNull(DrawingRecovery.candidate(folder, false))
        pending.recover(sandbox)
        val recovered = LocalDrawings(File(sandbox.filesDir, "drawings")).list().single().file
        check(CadTextGlyphs.sha256(recovered) == digest)
        check(DrawingRecovery.candidate(folder, false) == null)
        recovered.appendText("external edit")
        check(CadTextGlyphs.sha256(output) == digest)
        check(CadTextGlyphs.sha256(input) == before)
    }

    private fun providerRoundTrip() {
        val folder = File(targetContext.filesDir, "drawings/device-test-" + UUID.randomUUID())
        check(folder.mkdirs())
        val original = File(folder, "original.dwg")
        val candidate = File(folder, "candidate.dwg")
        val backup = File(folder, "original-copy.dwg")
        try {
            original.writeText("AC1027-before")
            candidate.writeText("AC1027-after")
            // Some Android filesystems reject hard links. Exercise the actual save fallback too.
            val saved = LocalDrawings(File(folder, "copies"))
                .saveVerified("copy.dwg", original, CadTextGlyphs.sha256(original)).drawing.file
            val shared = java.nio.file.Files.isSameFile(original.toPath(), saved.toPath())
            val extraBytes = if (shared) 0L else saved.length()
            check(DrawingStorage().bytes(folder) == original.length() + candidate.length() + extraBytes)
            check(saved.readBytes().contentEquals(original.readBytes()))
            check(saved.delete())
            val uri = DocumentsContract.buildDocumentUri(
                targetContext.packageName + ".documents", folder.name + "/" + original.name,
            )
            val before = CadTextGlyphs.sha256(original)
            val after = CadTextGlyphs.sha256(candidate)
            val publisher = MarkupCommit(targetContext)
            publisher.replace(uri, candidate, before, after)
            check(CadTextGlyphs.sha256(original) == after)
            check(runCatching { publisher.replace(uri, candidate, before, after) }.isFailure)
            check(CadTextGlyphs.sha256(original) == after)

            // Simulate restarting after the verified output was persisted but not published.
            original.copyTo(backup)
            val job = File(folder, "job")
            check(job.mkdir())
            val output = backup.copyTo(File(job, "output.dwg"))
            DrawingRecovery.prepare(output, uri, after)
            try {
                check(DrawingRecovery.candidate(job, false) == null)
            } finally {
                DrawingRecovery.finish(job)
            }
            val recovery = checkNotNull(DrawingRecovery.candidate(job, false))
            check(recovery.verify() == after)
            output.appendText("-changed")
            check(runCatching { recovery.verify() }.isFailure)
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun checkPenInput(activity: Activity) {
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val view = DrawingView(activity, { throw it }, {})
        view.visibility = android.view.View.INVISIBLE
        root.addView(view, 1, 1)
        try {
            val input = PenInput(view)
            fun stroke(tool: Int, peak: Float): PenPath {
                var path: PenPath? = null
                val start = android.os.SystemClock.uptimeMillis()
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = tool }
                fun sample(x: Float, force: Float) = MotionEvent.PointerCoords().apply {
                    this.x = x
                    y = 12f
                    pressure = force
                }
                fun dispatch(action: Int, x: Float, force: Float) {
                    val time = start + x.toLong()
                    val event = MotionEvent.obtain(start, time, action, 1, arrayOf(pointer),
                        arrayOf(sample(x, force)), 0, 0, 1f, 1f, 123, 0, android.view.InputDevice.SOURCE_STYLUS, 0)
                    try {
                        if (action == MotionEvent.ACTION_MOVE) {
                            event.addBatch(time + 10, arrayOf(sample(x + 10, .2f)), 0)
                        }
                        input.event(event, false, 12f, false, { _, _ -> }, {}) { path = it }
                    } finally {
                        event.recycle()
                    }
                }
                dispatch(MotionEvent.ACTION_DOWN, 0f, .2f)
                dispatch(MotionEvent.ACTION_MOVE, 10f, peak)
                dispatch(MotionEvent.ACTION_UP, 30f, 0f)
                return requireNotNull(path)
            }
            check(stroke(MotionEvent.TOOL_TYPE_STYLUS, .2f).widths == null)
            val widths = requireNotNull(stroke(MotionEvent.TOOL_TYPE_STYLUS, 1f).widths)
            check(widths.max() > widths.first() && widths.max() > widths.last())
            check(stroke(MotionEvent.TOOL_TYPE_FINGER, 1f).widths == null)
        } finally {
            root.removeView(view)
        }
    }

    private fun viewerLifecycle() {
        val intent = Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = startActivitySync(intent)
        waitForIdleSync()
        try {
            runOnMainSync {
                check(activity.window.decorView.isAttachedToWindow)
                checkPenInput(activity)
                callActivityOnPause(activity)
                callActivityOnResume(activity)
            }
            waitForIdleSync()
            check(!activity.isDestroyed)
        } finally {
            runOnMainSync { activity.finish() }
        }
    }
}
