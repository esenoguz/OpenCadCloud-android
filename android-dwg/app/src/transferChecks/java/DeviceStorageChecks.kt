package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal class DeviceStorageChecks(private val targetContext: Context) {
    fun draftRevisions() {
        val prefix = "draft-check-${UUID.randomUUID()}"
        val stores = mutableSetOf<String>()
        val sandbox = object : ContextWrapper(targetContext) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
        }
        try {
            val binding = DraftBinding("file:///current.dwg", "before", "10:20:30")
            val items = List(2) { index ->
                MarkupDraft(MeasurePoint(0.0, 0.0), MeasurePoint(1.0, 1.0), "Note $index", 1)
            }
            val array = JSONArray()
            items.forEach { array.put(DraftSession.markup(it)) }
            fun open(doc: DraftBinding) = DraftJournal(sandbox, doc, "markup")
            fun pending(doc: DraftBinding) = DraftSession.pendingMarkups(open(doc).restore())
            open(binding).write(JSONObject().put("pending", array))
            check(pending(binding) == items)
            open(binding).prepareCommit("after", items.take(1))
            // Re-open before and after publishing the candidate, without UI acknowledgement.
            check(pending(binding) == items)
            val published = binding.copy(revision = "after")
            check(pending(published) == items.takeLast(1))
            val copy = published.copy(uri = "file:///independent.dwg")
            check(pending(copy).isEmpty())
            DraftJournal.copySlots(sandbox, published, listOf("markup"), copy.uri)
            check(pending(copy) == items.takeLast(1))
            check(pending(copy.copy(frame = "different")).isEmpty())
            check(pending(published) == items.takeLast(1))
            val ink = binding.copy(uri = "file:///unrelated.dwg")
            val unfinished = JSONObject().put("note", "Pending").put("points", JSONArray("[[1,1],[2,2]]"))
            val journal = DraftJournal(sandbox, ink, "markup")
            journal.write(unfinished)
            val source = File(targetContext.cacheDir, "unrelated.dwg")
            val uri = Uri.parse(ink.uri)
            val request = DrawingSaveRequest(
                source, uri, uri, source.name, doubleArrayOf(1.0, 1.0, 2.0, 2.0),
                "Existing cloud", 1, 12L, delete = false, drawing = false,
                batch = emptyList(), binding = ink, submitted = emptyList(),
            )
            journal.prepareCurrentCommit("edited", DraftMutation.MARKUP, request)
            val edited = DraftJournal(sandbox, ink.copy(revision = "edited"), "markup")
            val preserved = checkNotNull(edited.restore())
            check(preserved.getString("note") == "Pending")
            check(preserved.getJSONArray("points").length() == 2)
            edited.prepareCurrentCommit("saved", DraftMutation.MARKUP, request.copy(handle = 0L, note = "Pending"))
            val consumed = DraftJournal(sandbox, ink.copy(revision = "saved"), "markup").restore()
            check(consumed?.has("note") != true && consumed?.has("points") != true)
        } finally {
            stores.forEach { targetContext.deleteSharedPreferences(it) }
        }
    }

    private fun checkLanguageSelection(sandbox: ContextWrapper) {
        val prior = AppLanguage.selected
        try {
            AppLanguage.initialize(sandbox)
            check(AppLanguage.choices.size >= 36)
            for (language in AppLanguage.choices) {
                AppLanguage.select(sandbox, language.code)
                check(AppLanguage.code == language.code)
                val expected = JSONObject(sandbox.assets.open("locales/${language.code}.json")
                    .bufferedReader().use { it.readText() })
                for (key in listOf("Depolama yönetimi", "Çizim doğruluğu", "Taslaklar", "E-posta doğrulama kodu")) {
                    check(AppLanguage.text(key) == expected.getString(key)) { language.code }
                }
            }
        } finally {
            AppLanguage.select(sandbox, prior)
        }
    }

    fun accountIsolation(accountOnly: Boolean = false) {
        check(targetContext.packageName == "com.opencadcloud.acadrust.lab")
        val prefix = "owner-check-${UUID.randomUUID()}"
        val root = File(targetContext.cacheDir, prefix)
        val stores = mutableSetOf<String>()
        val sandbox = object : ContextWrapper(targetContext) {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir() = File(root, "private")
            override fun getCacheDir() = root
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name".also { stores.add(it) }, mode)
        }
        check(root.mkdirs())
        try {
            if (!accountOnly) checkLanguageSelection(sandbox)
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
            fun worker(status: Int): GatewayClient {
                val gateway = GatewayClient(client.base) { url ->
                    check(url.path == "/api/library-spaces")
                    object : java.net.HttpURLConnection(url) {
                        override fun connect() = Unit
                        override fun disconnect() = Unit
                        override fun usingProxy() = false
                        override fun getResponseCode() = status
                        override fun getHeaderFields(): Map<String, List<String>> = emptyMap()
                        override fun getErrorStream() = "{}".byteInputStream()
                    }
                }
                gateway.restoreSession(checkNotNull(sessions.loadFor(gateway)), offline = true)
                return gateway
            }
            fun expectStatus(gateway: GatewayClient, status: Int) {
                val failure = runCatching { gateway.projects() }.exceptionOrNull()
                check(failure is GatewayFailure && failure.status == status)
            }
            expectStatus(worker(403), 403)
            check(access.resolve(alias) == original)
            val pending = worker(401)
            switchTo("b")
            val nextRevision = checkNotNull(sessions.sessionRevision())
            expectStatus(pending, 401)
            check(sessions.sessionRevision() == nextRevision)
            check(sync.files("a", "project", "child").isEmpty())
            check(access.resolve(alias) == null && access.resolve(original) == null)
            switchTo("a")
            check(access.resolve(alias) == original)
            expectStatus(worker(401), 401)
            check(sessions.sessionRevision() == null)
            check(access.resolve(alias) == null && access.resolve(original) == null)
            check(access.resolve(Uri.fromFile(input)) != null)
            switchTo("a")
            check(access.resolve(alias) == original)
            check(markupOwner(sandbox) == "a")
            fun picker() = checkNotNull(sessions.markupSession(
                sessions.sessionRevision(), CloudSessionStore.changes.value))
            val binding = DraftBinding(Uri.fromFile(input).toString(), "a".repeat(64), "0:0:1")
            val accountA = picker()
            val history = accountA.history(sandbox, binding.uri)
            val sample = File(root, "prior.json").apply {
                writeText("""[{"handle":"10","note":"sample","rect":[1,2,3,4]}]""")
            }
            history.archive("b".repeat(64), sample)
            val row = history.versions(binding.revision).single()
            fun read(session: MarkupSession) = kotlinx.coroutines.runBlocking {
                readTransferSource(sandbox, binding, session, catalog = row)
            }
            val ready = transferMarkups(read(accountA), emptyList(), binding)
            val pendingDrafts = mutableListOf<MarkupDraft>()
            accountA.publish { pendingDrafts.addAll(ready) }
            check(pendingDrafts.single().note == "sample")
            pendingDrafts.clear()
            switchTo("b")
            check(runCatching { read(accountA) }.isFailure)
            check(runCatching { read(picker()) }.isFailure)
            check(runCatching { accountA.publish { pendingDrafts.addAll(ready) } }.isFailure)
            switchTo("a")
            check(!accountA.current() && read(picker()).size == 1)
            val beforeExpiry = picker()
            val expired = JSONObject(checkNotNull(sessions.load())).put("expires", 1L)
            sessions.save(expired.toString())
            check(markupOwner(sandbox).isEmpty())
            check(runCatching { beforeExpiry.publish { pendingDrafts.addAll(ready) } }.isFailure)
            check(pendingDrafts.isEmpty())
            val offline = picker()
            check(runCatching { read(offline) }.isFailure)
            var localPublished = false
            offline.publish { localPublished = true }
            check(offline.owner.isEmpty() && localPublished && pendingDrafts.isEmpty())
            check(sessions.sessionRevision() == null)
            check(access.resolve(original) == null && access.resolve(alias) == null)
            check(access.resolve(Uri.fromFile(input)) != null)
            switchTo("a")
            check(markupOwner(sandbox) == "a" && access.resolve(alias) == original)
            check(runCatching { offline.publish { pendingDrafts.addAll(ready) } }.isFailure)
            check(pendingDrafts.isEmpty())
            if (accountOnly) return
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

    fun providerRoundTrip() {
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
}
