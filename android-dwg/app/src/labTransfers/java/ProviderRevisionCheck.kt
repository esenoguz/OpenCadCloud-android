package com.opencadcloud.bench

import android.content.Context
import android.content.ContextWrapper
import android.provider.DocumentsContract
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.util.UUID

internal fun checkProviderRevision(context: Context) {
    val folder = File(context.filesDir, "drawings/provider-revision-" + UUID.randomUUID())
    check(folder.mkdirs())
    val prefs = mutableSetOf<String>()
    val isolated = object : ContextWrapper(context) {
        override fun getFilesDir() = folder
        override fun getNoBackupFilesDir() = folder
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences((folder.name + "-" + name).also { prefs.add(it) }, mode)
    }
    try {
        val uri = DocumentsContract.buildDocumentUri(context.packageName + ".documents", "${folder.name}/plan.dwg")
        val original = File(folder, "plan.dwg")
        val candidate = File(folder, "candidate.dwg")
        val blank = CadFixtures.blank()
        original.writeBytes(blank)
        val before = CadTextGlyphs.sha256(original)
        candidate.writeBytes(CadEngine.draftLine(blank, doubleArrayOf(1.0, 2.0, 5.0, 6.0), 7))
        val after = CadTextGlyphs.sha256(candidate)
        val other = CadFixtures.sample()
        var calls = 0
        val changing = object : ContextWrapper(context) {
            override fun getFilesDir() = folder
            override fun getContentResolver() = super.getContentResolver().also {
                // First access reads the backup. The next opens the non-truncating probe.
                if (++calls == 2) original.writeBytes(other)
            }
        }
        val publication = DrawingSaveFallback.commitOrKeepLocal(
            candidate, after, "plan.dwg", LocalDrawings(File(folder, "copies"))
        ) { MarkupCommit(changing).replace(uri, candidate, before, after) }
        val (saved, reason) = publication
        check(publication.conflict)
        check(reason == "Dosya başka bir uygulamada değişmiş. Yeniden açın.")
        check(original.readBytes().contentEquals(other))
        check(requireNotNull(saved).readBytes().contentEquals(candidate.readBytes()))
        // An unchanged document can still be published through the same provider.
        MarkupCommit(changing).replace(uri, candidate, CadTextGlyphs.sha256(original), after)
        check(original.readBytes().contentEquals(candidate.readBytes()))
        check(File(folder, "markup-recovery").listFiles()?.isEmpty() == true)

        // A separate provider file changes after a successful write, just before
        // read-back. Neither a rollback nor alias redirection may replace it.
        val lateUri = DocumentsContract.buildDocumentUri(context.packageName + ".documents",
            "${folder.name}/late.dwg")
        val late = File(folder, "late.dwg").apply { writeBytes(blank) }
        var accesses = 0
        val concurrent = object : ContextWrapper(isolated) {
            override fun getContentResolver() = super.getContentResolver().also {
                accesses++
                if (accesses == 3) {
                    check(late.readBytes().contentEquals(candidate.readBytes()))
                    late.writeBytes(other)
                }
            }
        }
        val lateSave = DrawingSaveFallback.commitOrKeepLocal(
            candidate, after, "late.dwg", LocalDrawings(File(folder, "copies"))
        ) { MarkupCommit(concurrent).replace(lateUri, candidate, before, after) }
        check(accesses == 3 && lateSave.conflict && late.readBytes().contentEquals(other))
        check(checkNotNull(lateSave.local).readBytes().contentEquals(candidate.readBytes()))
        val jobDir = checkNotNull(File(folder, "markup-recovery").listFiles()).single()
        val backup = checkNotNull(DrawingRecovery.candidate(jobDir, true))
        check(backup.target == lateUri.toString() && backup.verify() == before)
        val lateAliases = isolated.getSharedPreferences("drawing-origins", 0)
        val lateKey = android.net.Uri.fromFile(late)
        check(lateAliases.edit().putString(lateKey.toString(), lateUri.toString()).commit())
        val priorAliases = lateAliases.all.toMap()
        lateSave.redirectOrigins(isolated, lateUri, lateKey, late)
        check(lateAliases.all == priorAliases)

        // Interrupt a short write. If the staging file changed, the recorded
        // bytes still identify our prefix. A concurrent target must survive.
        val partial = File(folder, "partial.dwg")
        val partialUri = DocumentsContract.buildDocumentUri(context.packageName + ".documents",
            "${folder.name}/partial.dwg")
        val scratch = File(folder, "pending.dwg")
        val recoveryRoot = File(folder, "markup-recovery")
        val rejectedStore = File(folder, "rejected")
        for (foreign in listOf(false, true)) {
            partial.writeBytes(blank)
            candidate.copyTo(scratch, overwrite = true)
            var writes = 0
            val interrupted = MarkupCommit(isolated) { fd, buffer, offset, length ->
                when (++writes) {
                    1 -> android.system.Os.write(fd, buffer, offset, 257)
                    2 -> {
                        check(offset == 257 && partial.length() == 257L)
                        if (foreign) partial.writeBytes(other) else scratch.writeBytes(other)
                        throw java.io.IOException("Injected short write")
                    }
                    else -> android.system.Os.write(fd, buffer, offset, length)
                }
            }
            val attempt = runCatching {
                DrawingSaveFallback.commitOrKeepLocal(scratch, after, "partial.dwg", LocalDrawings(rejectedStore)) {
                    interrupted.replace(partialUri, scratch, before, after)
                }
            }
            if (foreign) {
                val copy = attempt.getOrThrow()
                check(copy.conflict && writes == 2 && partial.readBytes().contentEquals(other))
                check(CadTextGlyphs.sha256(checkNotNull(copy.local)) == after)
                val retained = checkNotNull(recoveryRoot.listFiles()).single { it != jobDir }
                check(checkNotNull(DrawingRecovery.candidate(retained, true)).verify() == before)
            } else {
                check(attempt.isFailure && writes >= 3 && partial.readBytes().contentEquals(blank))
                check(!rejectedStore.exists() && recoveryRoot.listFiles()?.single() == jobDir)
            }
        }
        // A shortened output can reach EOF without a write exception.
        partial.writeBytes(blank)
        scratch.writeBytes(candidate.readBytes().copyOf(513))
        val truncated = runCatching { MarkupCommit(isolated).replace(partialUri, scratch, before, after) }
        check(truncated.exceptionOrNull()?.message == "Kayıt tamamlanamadı; orijinal dosya geri yüklendi.")
        check(partial.readBytes().contentEquals(blank))

        val opener = DrawingOpenCoordinator(isolated, RecentDrawings(File(folder, "recent-drawings")),
            LocalDrawings(File(folder, "drawings")))
        val job = File(folder, "markup-jobs/" + UUID.randomUUID()).apply { check(mkdirs()) }
        val output = candidate.copyTo(File(job, "output.dwg"))
        val receipt = DrawingSaveResult(uri, output, after, "", retainedOutput = true)
        check(receipt.resumeUri == uri)
        check(!DocumentAccess(isolated).snapshot()(android.net.Uri.fromFile(output)))
        fun stage(result: DrawingSaveResult = receipt) = opener.stage(uri, null,
            File.createTempFile("stage-", ".dwg", folder), 0, null, null, saved = result) { true }
        check(stage().hash == after)
        val access = DocumentAccess(isolated)
        val source = opener.describe(uri, "plan.dwg", false)
        val initial = File(folder, "initial.dwg")
        val first = opener.stage(uri, null, initial, source.sizeHint, null, null) { true }
        val (recent, destination) = opener.rememberSource(uri, source, initial, first)
        val alias = android.net.Uri.fromFile(recent)
        val origins = isolated.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
        val routes = origins.all.toMap()
        publication.redirectOrigins(isolated, uri, alias, recent)
        check(origins.all == routes)
        check(runCatching { MarkupCommit.replaceFile(original, candidate, before, after) }
            .exceptionOrNull() is DrawingRevisionConflict)
        check(destination == uri && access.sourceForOpen(alias, null, false)?.uri == alias)
        fun reopen(selected: android.net.Uri): DrawingOpenCoordinator.Staged {
            val resolved = checkNotNull(access.sourceForOpen(selected, alias, true))
            check(resolved.uri == uri && resolved.fallback == recent)
            val info = opener.describe(uri, "plan.dwg", false)
            val file = File.createTempFile("reopen-", ".dwg", folder)
            val staged = opener.stage(resolved.uri, resolved.fallback, file, info.sizeHint, null, null) { true }
            check(opener.rememberSource(uri, info, file, staged) == (recent to uri))
            return staged
        }
        DrawingRecovery.prepare(output, uri, after)
        try {
            original.writeBytes(other)
            check(runCatching { stage() }.exceptionOrNull()?.message == "Dosya değişmiş. Yeniden açın.")
            check(original.readBytes().contentEquals(other))
            check(CadTextGlyphs.sha256(recent) == after)
            val updated = reopen(alias)
            check(updated.fallbackFile == null && updated.hash != after)
            check(updated.hash == CadTextGlyphs.sha256(original) && updated.hash == CadTextGlyphs.sha256(recent))
            check(original.renameTo(File(folder, "moved.dwg")))
            val offline = reopen(uri)
            check(offline.fallbackFile == recent && offline.hash == updated.hash)
            check(access.sourceForOpen(uri, android.net.Uri.fromFile(output), true)?.fallback == null)
            check(runCatching { stage() }.isFailure)
        } finally {
            DrawingRecovery.finish(job)
        }
        val recovered = stage()
        check(recovered.hash == after && recovered.fallbackFile == null && !original.exists())
        check(runCatching { stage(receipt.copy(hash = before)) }.isFailure)
        check(runCatching { stage(receipt.copy(target = android.net.Uri.fromFile(candidate))) }.isFailure)
        check(DrawingRecovery.candidate(job, false) != null)
        val refreshed = File(folder, "refreshed.dwg")
        val stagedSave = opener.stage(uri, null, refreshed, 0, null, null, saved = receipt) { true }
        val refreshInfo = opener.describe(uri, "plan.dwg", false)
        opener.rememberSource(uri, refreshInfo, refreshed, stagedSave, receipt.copy(hash = before))
        check(DrawingRecovery.candidate(job, false) != null)
        val (restored, target) = opener.rememberSource(uri, refreshInfo, refreshed, stagedSave, receipt)
        check(target == uri && CadTextGlyphs.sha256(restored) == after)
        check(DrawingRecovery.candidate(job, false) == null && stage().hash == after)
        check(output.readBytes().contentEquals(candidate.readBytes()))
        output.writeBytes(other)
        check(runCatching { stage() }.exceptionOrNull()?.message == "Dosya değişmiş. Yeniden açın.")
        val ordinary = DrawingSaveFallback.commitOrKeepLocal(
            candidate, after, "readonly.dwg", LocalDrawings(File(folder, "copies"))
        ) { throw SecurityException() }
        val binding = DraftBinding(uri.toString(), before, "0:0:1")
        val small = org.json.JSONObject().put("completed", true)
        DraftJournal(isolated, binding, "measure").write(small)
        val large = org.json.JSONObject().put("note", "")
        val overhead = DraftSession.wrap(binding, large).toByteArray().size
        large.put("note", "x".repeat(DraftSession.MAX_BYTES - overhead))
        DraftJournal(isolated, binding, "mtext").write(large)
        val request = DrawingSaveRequest(recent, uri, uri, "plan.dwg", DoubleArray(4), "", 7, 0L,
            false, true, emptyList(), binding, emptyList())
        val destinationUri = android.net.Uri.fromFile(checkNotNull(ordinary.local))
        val fork = binding.copy(uri = destinationUri.toString())
        check(fork.uri.length > binding.uri.length)
        val warnings = SaveFollowUps()
        DrawingSaveCoordinator.redirectDrafts(ordinary, isolated, request, destinationUri, warnings)
        check(warnings.failed && origins.all == routes)
        check(DraftJournal(isolated, fork, "measure").restore() == null)
        check(DraftJournal(isolated, binding, "mtext").restore()?.getString("note") == large.getString("note"))
        DraftJournal(isolated, binding, "mtext").write(org.json.JSONObject().put("note", "short"))
        val clean = SaveFollowUps()
        DrawingSaveCoordinator.redirectDrafts(ordinary, isolated, request, destinationUri, clean)
        check(!clean.failed && DraftJournal(isolated, fork, "measure").restore()?.getBoolean("completed") == true)
        check(DraftJournal(isolated, fork, "mtext").restore()?.getString("note") == "short")
        val redirected = android.net.Uri.fromFile(checkNotNull(ordinary.local)).toString()
        check(origins.getString(alias.toString(), null) == redirected)
        check(origins.getString(uri.toString(), null) == redirected)
    } finally {
        prefs.forEach { context.deleteSharedPreferences(it) }
        folder.deleteRecursively()
    }
}
