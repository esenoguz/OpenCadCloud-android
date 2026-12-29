package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import com.opencadcloud.acadrust.CadEngine
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs
import com.opencadcloud.bench.session.DrawingSession
import com.opencadcloud.bench.session.DrawingRequests
import java.io.File
import java.nio.file.Files
import org.json.JSONObject

/** Simulate an unavailable linked original without modifying actual recent documents. */
internal fun checkRecentFallback(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "recent-check-").toFile()
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences((root.name + "-" + name).also { prefs.add(it) }, mode)
    }
    try {
        val origins = app.getSharedPreferences("drawing-origins", 0)
        val history = File(root, "recent-drawings")
        val opener = DrawingOpenCoordinator(app, RecentDrawings(history), LocalDrawings(File(root, "drawings")))
        val missing = File(root, "unavailable.dwg")
        val target = Uri.fromFile(missing)
        val store = LocalDrawings(history)
        val backup = store.save("Kat.dwg", reuse = false) { CadFixtures.blank().inputStream() }.drawing.file
        val other = store.save("Kat.dwg", reuse = false) { CadFixtures.sample().inputStream() }.drawing.file
        val otherHash = CadTextGlyphs.sha256(other)
        CadTextGlyphs.save(backup, JSONObject().put("textGlyphs", JSONObject()))
        val metadata = CadTextGlyphs.sidecar(backup).readBytes()
        val key = Uri.fromFile(backup).toString()
        val second = Uri.fromFile(other).toString()
        check(origins.edit().putString(key, target.toString()).putString(second, target.toString()).commit())
        check(backup.setLastModified(other.lastModified() - 5000))
        val source = opener.describe(target, missing.name, false)
        val input = File(root, "stage.dwg")
        val staged = opener.stage(target, backup, input, 0, null, null) { true }
        check(staged.fallbackFile == backup && CadTextGlyphs.sidecar(input).readBytes().contentEquals(metadata))
        RamScene().use { ram ->
            val name = File(root, "ram.dwg")
            val reader = SceneInput(ram::input)
            val memory = opener.stage(target, backup, name, 0, ram, reader) { true }
            check(memory.key == staged.key && reader.bytes(CadTextGlyphs.sidecar(name)).contentEquals(metadata))
            val retry = DrawingOpenCoordinator.RamRetry(target, "Kat.dwg", memory.hash, backup, memory.key)
            val binding = checkNotNull(retry.pinBinding(target, "10:20:2"))
            val expected = DisplayedShare(binding, CloudSessionStore.changes.value)
            check(opener.durableFile(retry, expected) { true } == backup)
            val library = LocalDrawings(File(root, "drawings"))
            CadTextGlyphs.save(backup, JSONObject().put("font", "changed"))
            check(runCatching { opener.saveRam("Kat.dwg", retry, expected) }.isFailure)
            check(library.list().isEmpty())
            CadTextGlyphs.sidecar(backup).writeBytes(metadata)
            val saved = opener.saveRam("Kat.dwg", retry, expected)
            check(saved.added && CadTextGlyphs.sha256(saved.drawing.file) == memory.hash)
            check(CadTextGlyphs.sidecar(saved.drawing.file).readBytes().contentEquals(metadata))
            check(!opener.saveRam("Kat.dwg", retry, expected).added && library.list().size == 1)
            check(runCatching { opener.durableFile(retry, expected) { it != Uri.fromFile(backup) } }.isFailure)
            check(runCatching { opener.durableFile(retry.copy(copy = other), expected) { true } }.isFailure)
            check(binding.uri == target.toString() && binding.revision == CadTextGlyphs.sha256(backup))
            check(retry.pinBinding(Uri.fromFile(other), binding.frame) == null)
            check(retry.pinBinding(target, "0:0:NaN") == null)
            check(retry.copy(hash = null).pinBinding(target, binding.frame) == null)
            val link = mapOf("_project" to "lab", "_owner" to "test", "_version" to "v1", "_syncedHash" to memory.hash)
            check(RecordWorkflow.confirmedPin(link, "test", binding))
            check(!RecordWorkflow.confirmedPin(link, "other", binding))
            check(!RecordWorkflow.confirmedPin(link, "test", binding.copy(revision = otherHash)))
            check(!RecordWorkflow.confirmedPin(link + ("_queuedHash" to otherHash), "test", binding.copy(revision = otherHash)))
        }
        val (recent, destination) = opener.rememberSource(target, source, input, staged)
        check(recent == backup && destination == target && !missing.exists())
        check(CadTextGlyphs.sha256(other) == otherHash && CadTextGlyphs.sidecar(backup).readBytes().contentEquals(metadata))
        check(origins.edit().putString(key, second).commit())
        check(runCatching { opener.rememberSource(target, source, input, staged) }.isFailure)
        check(runCatching { opener.stage(target, backup, File(root, "wrong.dwg"), 0, null, null) { true } }.isFailure)
        check(!File(root, "wrong.dwg").exists())
        missing.writeBytes(backup.readBytes())
        val fresh = opener.stage(target, backup, File(root, "fresh.dwg"), 0, null, null) { true }
        check(fresh.fallbackFile == null && fresh.hash == staged.hash && fresh.key != staged.key)
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

/** Real queue files, synthetic sessions and no scheduler or network access. */
internal fun checkSavedQueue(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "queue-check-").toFile()
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = root
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences((root.name + "-" + name).also { prefs.add(it) }, mode)
    }
    try {
        val sessions = CloudSessionStore(app)
        fun login(owner: String) = sessions.save(JSONObject().put("account", owner)
            .put("base", "https://queue.invalid")
            .put("expires", System.currentTimeMillis() + 60000).toString())
        var scheduled = 0
        val queue = DrawingSync(app, scheduleWork = { scheduled++ }, networkAllowed = { false })
        val input = File(root, "plan.dwg").apply { writeBytes(CadFixtures.blank()) }
        val output = File(root, "output.dwg").apply { writeBytes(CadFixtures.sample()) }
        val uri = Uri.fromFile(input)
        val folder = File(root, "drawing-sync")
        val index = File(folder, "links.json")
        fun capture() = queue.captureSaveLink(uri, sessions.sessionRevision(), CloudSessionStore.changes.value)
        fun expected() = DisplayedShare(DraftBinding(uri.toString(), CadTextGlyphs.sha256(output), "frame"),
            CloudSessionStore.changes.value)
        fun save(link: DrawingSync.SaveLink, revision: DisplayedShare) =
            queue.enqueue(uri, input.name, output, linkedOnly = true, expected = revision, savedLink = link)
        fun reject(link: DrawingSync.SaveLink, revision: DisplayedShare) {
            val before = index.readBytes()
            val files = folder.list()!!.toSet()
            val jobs = scheduled
            check(runCatching { save(link, revision) }.isFailure)
            check(index.readBytes().contentEquals(before) && files == folder.list()!!.toSet() && scheduled == jobs)
        }
        check(capture() == null)
        login("one")
        check(capture() == null)
        queue.enqueue(uri, input.name, input)
        val first = checkNotNull(capture())
        val edited = expected()
        reject(first, edited.copy(binding = edited.binding.copy(revision = CadTextGlyphs.sha256(input))))
        save(first, edited)
        check(scheduled == 2)
        val row = org.json.JSONArray(index.readText()).getJSONObject(0)
        check(row.getString("hash") == edited.binding.revision)
        check(File(row.getString("snapshot")).readBytes().contentEquals(output.readBytes()))
        reject(first, edited)
        val updated = checkNotNull(capture())
        login("two")
        queue.enqueue(uri, input.name, input)
        check(org.json.JSONArray(index.readText()).length() == 2)
        reject(updated, edited)
        reject(updated, expected())
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

/** Open a generated provider document and read back the private share snapshot. */
internal fun checkRamProvider(context: Context) {
    val cache = File(context.cacheDir, "shared-drawings").apply { mkdirs() }
    val root = Files.createTempDirectory(cache.toPath(), "provider-check-").toFile()
    val prefs = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getCacheDir() = root
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences((root.name + "-" + name).also { prefs.add(it) }, mode)
    }
    try {
        val input = File(root, "plan.dwg")
        val bytes = CadFixtures.sample()
        input.writeBytes(bytes)
        val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", input)
        val library = LocalDrawings(File(app.filesDir, "drawings"))
        val opener = DrawingOpenCoordinator(app, RecentDrawings(File(app.filesDir, "recent-drawings")), library)
        val staged = RamScene().use { ram ->
            opener.stage(uri, null, File(root, "ram.dwg"), 0, ram, SceneInput(ram::input)) { true }
        }
        val retry = DrawingOpenCoordinator.RamRetry(uri, input.name, staged.hash, sourceKey = staged.key)
        val binding = checkNotNull(retry.pinBinding(uri, "0:0:1"))
        val expected = DisplayedShare(binding, CloudSessionStore.changes.value)
        val output = opener.shareRam(input.name, retry, expected)
        check(output != uri && library.list().isEmpty())
        input.writeBytes(CadFixtures.blank())
        check(runCatching { opener.shareRam(input.name, retry, expected) }.isFailure)
        check(runCatching { opener.saveRam(input.name, retry, expected) }.isFailure)
        check(library.list().isEmpty())
        check(context.contentResolver.openInputStream(output)!!.use { it.readBytes().contentEquals(bytes) })
        input.writeBytes(bytes)
        val saved = opener.saveRam(input.name, retry, expected).drawing
        check(saved.file.readBytes().contentEquals(bytes))
        check(SavedRamShare.from(expected, saved, emptyList()) == null)
        val copy = checkNotNull(SavedRamShare.from(expected, saved, library.list()))
        check(copy.matches(binding) && copy.uri == Uri.fromFile(saved.file) && copy.uri != uri)
        check(!copy.matches(binding.copy(frame = "1:1:1")) && !copy.matches(null))
        check(SavedRamShare.from(expected.copy(generation = expected.generation - 1), saved, library.list()) == null)
        val upload = UploadChoice(expected.copy(binding = copy.binding), copy.uri, null)
        check(upload.matches(copy.binding, copy.uri) && !upload.matches(binding, uri))
        input.writeBytes(CadFixtures.blank())
        upload.expected.verify(CadTextGlyphs.sha256(copy.file))
        check(opener.durableFile(retry, expected, copy) { true } == saved.file)
        check(runCatching { opener.durableFile(retry, expected, copy) { it != copy.uri } }.isFailure)
        check(runCatching { opener.durableFile(retry, expected, copy) { it != uri } }.isFailure)
        val shared = opener.shareRam(input.name, retry, expected, copy)
        check(shared != uri && context.contentResolver.openInputStream(shared)!!.use { it.readBytes().contentEquals(bytes) })
        copy.file.writeBytes(input.readBytes())
        check(runCatching { opener.durableFile(retry, expected, copy) { true } }.isFailure)
        check(runCatching { opener.shareRam(input.name, retry, expected, copy) }.isFailure)
        check(runCatching { upload.expected.verify(CadTextGlyphs.sha256(copy.file)) }.isFailure)
        check(root.walkTopDown().none { it.extension == "part" })
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

/** Exercise the provider without launching a chooser or sending data. */
internal fun checkDisplayedShare(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "share-check-").toFile()
    val app = object : ContextWrapper(context) {
        override fun getCacheDir() = root
    }
    try {
        val input = File(root, "door.dwg")
        val original = CadFixtures.blank()
        input.writeBytes(original)
        val binding = DraftBinding(Uri.fromFile(input).toString(), CadTextGlyphs.sha256(input), "frame")
        val expected = DisplayedShare(binding, CloudSessionStore.changes.value)
        val opened = Uri.fromFile(input)
        val choice = UploadChoice(expected, opened, null)
        check(choice.matches(binding, opened))
        check(!choice.matches(binding.copy(revision = "different"), opened))
        check(!choice.matches(binding, Uri.fromFile(File(root, "other.dwg"))))
        check(!choice.matches(null, null))
        check(!choice.copy(expected = expected.copy(generation = expected.generation - 1)).matches(binding, opened))
        val snapshots = app.drawingShareStore()
        fun snapshot() = app.createDrawingShareSnapshot(input.name, input, expected)
        fun replace() = input.writeBytes(original + byteArrayOf(1))
        replace()
        check(runCatching { snapshot() }.exceptionOrNull()?.message == "Dosya değişmiş. Yeniden açın.")
        check(snapshots.list().isEmpty())
        check(runCatching { expected.verify(CadTextGlyphs.sha256(input)) }.isFailure)
        input.writeBytes(original)
        expected.verify(binding.revision)
        check(runCatching { expected.copy(generation = expected.generation - 1).verify(binding.revision) }.isFailure)
        val uri = snapshot()
        check(uri.authority == context.packageName + ".files")
        val other = app.createDrawingShareSnapshot("Second.dwg", input, expected)
        check(uri.path == other.path && other.lastPathSegment == SHARE_FILE)
        val column = android.provider.OpenableColumns.DISPLAY_NAME
        app.contentResolver.query(other, arrayOf(column), null, null, null)!!.use {
            check(it.moveToFirst() && it.getString(0) == "Second.dwg")
        }
        replace()
        check(runCatching { snapshot() }.isFailure)
        val copy = snapshots.list().single().file
        check(copy.readBytes().contentEquals(original))
        check(root.walkTopDown().none { it.extension == "part" })
    } finally {
        root.deleteRecursively()
    }
}

/** Two external versions can share DWG bytes while only one supplies font metadata. */
internal fun checkFontCopies(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "font-copies-").toFile()
    try {
        val library = LocalDrawings(File(root, "drawings"))
        val input = File(root, "sample.dwg")
        input.writeBytes(CadFixtures.blank())
        val binding = DraftBinding(Uri.fromFile(input).toString(), CadTextGlyphs.sha256(input), "frame")
        fun save() = library.saveDisplayed(input.name, input, binding)
        CadTextGlyphs.save(input, JSONObject().put("textGlyphs", JSONObject()))
        val original = save()
        val font = CadTextGlyphs.sidecar(original.drawing.file)
        check(original.added && CadTextGlyphs.matches(font, binding.revision))
        val expected = font.readBytes()
        check(CadTextGlyphs.sidecar(input).delete())
        val plain = save()
        check(plain.added && !CadTextGlyphs.sidecar(plain.drawing.file).exists())
        val repeat = save()
        check(!repeat.added && repeat.drawing.file == plain.drawing.file)
        check(library.list().size == 2 && font.readBytes().contentEquals(expected))
    } finally {
        root.deleteRecursively()
    }
}

/** Disposable library and preferences. Never change the user's open documents. */
internal fun checkNewTabs(context: Context) {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "new-tabs-").toFile()
    val stores = mutableSetOf<String>()
    val app = object : ContextWrapper(context) {
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences((root.name + "-" + name).also { stores.add(it) }, mode)
    }
    try {
        val manager = DrawingTabManager(app)
        fun tab(file: File): DocumentTab {
            val uri = Uri.fromFile(file)
            return DocumentTab(manager.documentKey(uri), uri.toString(), file.name)
        }
        fun journal(tab: DocumentTab) = DraftJournal(app, DraftBinding(tab.source, "same", "frame"), "line")
        val fixtures = DrawingLibrary(File(root, "drawings"))
        val first = fixtures.create("root", "Kat.dwg", false).apply { writeBytes(CadFixtures.blank()) }
        val original = first.readBytes()
        val a = tab(first)
        val session = DrawingSession().presented(a, false)
        journal(a).write(JSONObject().put("color", 3))
        registerVerifiedPlan(app, original)
        val second = fixtures.create("root", "Kat.DWG", false)
        val b = tab(second)
        check(second.name == "Kat (1).dwg" && a.key != b.key)
        val pending = session.opening(null, null, a.key)
        check(pending.recoveryTab == a)
        check(pending.copy(tabs = pending.tabs.filterSources { false }).recoveryTab == null)
        check(pending.finishOpening().opening(a.key, null).recoveryTab == null)
        val requests = DrawingRequests()
        val previous = requests.begin(a.source)
        requests.published(previous)
        val current = requests.begin(b.source)
        requests.published(previous)
        check(!requests.consumeFrame())
        requests.published(current)
        check(requests.consumeFrame() && !requests.consumeFrame())
        check(pending.keepPreviousFrame && pending.finishOpening().tabs.current == a)
        val restored = DocumentTabs.restore(pending.presented(b, false).tabs.encode())
        check(restored.shown && restored.items.first() == a && restored.current?.source == b.source)
        val neighbor = DrawingSession(tabs = restored).close(b.key).opening(a.key, null, b.key)
        check(neighbor.recoveryTab == null)
        check(journal(b).restore() == null)
        // Equal bytes remove the revision hash as a way of distinguishing tabs.
        second.writeBytes(original)
        val library = LocalDrawings(File(root, "drawings"))
        val recent = RecentDrawings(File(root, "recent-drawings"))
        val opener = DrawingOpenCoordinator(app, recent, library)
        fun open(file: File): Pair<File, Uri> {
            val uri = Uri.fromFile(file)
            val info = opener.describe(uri, file.name, false)
            val input = File.createTempFile("stage-", ".dwg", root)
            val staged = opener.stage(uri, null, input, info.sizeHint, null, null) { true }
            return opener.rememberSource(uri, info, input, staged)
        }
        val (sourceA, targetA) = open(first)
        val (sourceB, targetB) = open(second)
        check(sourceA != sourceB && targetA == Uri.fromFile(first) && targetB == Uri.fromFile(second))
        val hash = CadTextGlyphs.sha256(first)
        val binding = DraftBinding(targetB.toString(), hash, "0:0:1")
        val existing = library.saveDisplayed(second.name, sourceB, binding)
        check(!existing.added && existing.drawing.file == second && library.list().size == 2)
        val command = DrawingSaveRequest(sourceB, targetB, targetB, second.name, DoubleArray(4),
            "0 0 1 2 0 0 40 20\n", 7, 0L, delete = false, drawing = true,
            batch = emptyList(), binding = binding, submitted = emptyList())
        fun submit(value: DrawingSaveRequest) =
            DrawingSaveCoordinator.save(app, value).get(30, java.util.concurrent.TimeUnit.SECONDS)
        val rejected = runCatching { submit(command.copy(target = targetA)) }.exceptionOrNull()
        check(rejected?.cause?.message == "Dosya değişmiş. Yeniden açın.")
        check(second.readBytes().contentEquals(original))
        val saved = submit(command)
        check(saved.target == targetB && saved.hash != hash && CadTextGlyphs.sha256(second) == saved.hash)
        // A committed recovery copy must replace the old source across a
        // failed refresh or recreation, without displacing the neighboring tab.
        val recovery = b.copy(source = Uri.fromFile(saved.source).toString())
        val committed = DrawingSession(tabs = restored).committed(recovery,
            binding.copy(revision = saved.hash))
        check(committed.awaitingSavedFrame && committed.tabs.current?.source == recovery.source)
        val retry = DrawingSession(tabs = DocumentTabs.restore(committed.tabs.encode()))
        check(retry.binding == null && !retry.awaitingSavedFrame)
        check(retry.tabs.items.first() == a && retry.tabs.current?.source == recovery.source)
        check(CadTextGlyphs.sha256(File(Uri.parse(retry.tabs.current!!.source).path!!)) == saved.hash)
        val savedUri = checkNotNull(committed.binding).uri
        check(!committed.canContinueSave(savedUri, saved.hash, 1L, 1L))
        check(!retry.canContinueSave(savedUri, saved.hash, 1L, 1L))
        val presented = committed.presented(recovery, quiet = true)
        check(presented.canContinueSave(savedUri, saved.hash, 1L, 1L))
        check(!presented.canContinueSave(savedUri, saved.hash, 1L, 2L))
        check(!presented.canContinueSave(a.source, saved.hash, 1L, 1L))
        check(!presented.canContinueSave(savedUri, hash, 1L, 1L))
        val (reopened, target) = open(second)
        check(target == targetB && CadTextGlyphs.sha256(reopened) == saved.hash)
        val staged = File(root, "catalog.dwg")
        check(runCatching { stageBoundDrawing(reopened, staged, binding) }.exceptionOrNull()?.message ==
            "Dosya değişmiş. Yeniden açın.")
        check(!staged.exists())
        val savedBinding = binding.copy(revision = saved.hash)
        check(stageBoundDrawing(reopened, staged, savedBinding) == saved.hash)
        check(runCatching { stageBoundDrawing(first, staged, binding) }.isFailure)
        check(CadTextGlyphs.sha256(staged) == saved.hash)
        val bytes = staged.readBytes()
        CadEngine.simplePlan(bytes)
        val drafts = readDraftCatalog(CadEngine.catalog(bytes, 3).decodeToString(), 0.0, 0.0, 1.0)
        check(drafts.single().command.points == listOf(MeasurePoint(0.0, 0.0), MeasurePoint(40.0, 20.0)))
        check(!library.saveDisplayed(second.name, reopened, binding.copy(revision = saved.hash)).added)
        check(library.list().size == 2 && sourceA.readBytes().contentEquals(original))
        check(first.readBytes().contentEquals(original) && journal(a).restore()?.getInt("color") == 3)
    } finally {
        stores.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}
