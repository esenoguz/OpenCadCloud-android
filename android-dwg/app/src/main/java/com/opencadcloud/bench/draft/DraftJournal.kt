package com.opencadcloud.bench

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject
import java.security.MessageDigest

/** Small draft-only journal; persistence never includes drawing geometry. */
internal class DraftJournal(context: Context, val binding: DraftBinding, slot: String, val recovery: Int = 0) {
    private val app = context.applicationContext
    private val storage = binding.copy(uri = app.drawingStorageKey(Uri.parse(binding.uri)))
    private var sizeWarningShown = false
    private val slotName = slot
    // Each drawing has its own journal.
    private val preferences = store(app, storage.uri)
    private val key = digest(storage.uri + "\n" + slot)
    private fun read(name: String) = preferences.getString(name, null)
    private var previous: String? = read(key)

    private fun archiveKey(revision: String, frame: String) =
        "$key.recovery.$revision.${digest(frame)}"

    fun restore(): JSONObject? = DraftSession.recover(storage, previous, read("$key.commit")) {
        read(archiveKey(storage.revision, storage.frame))
    }

    private fun retainPrevious(editor: SharedPreferences.Editor): Boolean {
        val raw = previous ?: return false
        if (DraftSession.restore(storage, raw, read("$key.commit"), active = true) != null) return false
        val archive = runCatching {
            val stored = JSONObject(raw)
            archiveKey(stored.getString("revision"), stored.getString("frame"))
        }.getOrElse { "$key.recovery.unknown.${digest(raw)}" }
        editor.putString(archive, raw)
        return true
    }
    // Called on the writer worker before publishing the verified DWG, covering a crash before UI acknowledgement.
    fun prepareCommit(nextRevision: String, submitted: List<MarkupDraft>, job: String? = null) {
        val transaction = JSONObject().put("from", storage.revision).put("to", nextRevision)
            .put("submitted", org.json.JSONArray().also { a -> submitted.forEach { a.put(DraftSession.markup(it)) } })
        check(commitTransaction(transaction, job)) {
            "Taslak kurtarma kaydı yazılamadı; DWG değiştirilmedi."
        }
    }
    fun prepareCurrentCommit(nextRevision: String, mutation: DraftMutation, request: DrawingSaveRequest) {
        require(mutation.slot == slotName)
        val state = restore() ?: JSONObject()
        val fields = if (mutation == DraftMutation.MARKUP && request.handle != 0L) {
            if (!request.delete && DraftSession.matchesCloudEdit(state, storage.frame, request.handle,
                    request.note, request.color, request.rect)) mutation.fields else emptyList()
        } else mutation.consumedFields(request.handle, state.optJSONObject("command")?.optLong("handle"))
        if (fields.isEmpty()) return prepareCommit(nextRevision, emptyList())
        val snapshot = JSONObject()
        val consumed = if (mutation == DraftMutation.COMMAND) fields + listOf("original", "layerId") else fields
        consumed.forEach { if (state.has(it)) snapshot.put(it, state.get(it)) }
        val transaction = JSONObject().put("from", storage.revision).put("to", nextRevision)
            .put("submitted", org.json.JSONArray()).put("clearCurrent", snapshot)
        if (mutation == DraftMutation.MARKUP && state.has("color"))
            transaction.put("markupColor", state.getInt("color"))
        check(commitTransaction(transaction, request.jobId.toString())) {
            "Taslak kurtarma kaydı yazılamadı; DWG değiştirilmedi."
        }
    }
    private fun commitTransaction(transaction: JSONObject, job: String?): Boolean {
        if (job != null) transaction.put("job", job).put("frame", storage.frame)
        val editor = preferences.edit()
        // Fold the previous verified publication before replacing its acknowledgement.
        // Inactive tools may remain unopened across several saves of the same drawing.
        restore()?.let {
            retainPrevious(editor)
            editor.putString(key, DraftSession.wrap(storage, it))
        }
        return synchronized(preferences) {
            editor.putString(key + ".commit", transaction.toString()).commit()
        }
    }
    private fun stageCopy(uri: String, editor: SharedPreferences.Editor) {
        val target = digest(uri + "\n" + slotName)
        read(key)?.let { raw ->
            val value = JSONObject(raw)
            require(value.getInt("schema") == 1 && value.getString("uri") == storage.uri)
            val destination = DraftBinding(uri, value.getString("revision"), value.getString("frame"))
            // A longer recovery URI can push a previously valid slot over its byte limit.
            editor.putString(target, DraftSession.wrap(destination, value.getJSONObject("state")))
        }
        read("$key.commit")?.let { editor.putString("$target.commit", it) }
    }

    // A verified fork leaves the source revision unchanged. Consume only the
    // submitted edits, using the same snapshot checks as a normal reopen.
    private fun acknowledgeCopy(hash: String, job: String? = null) {
        val raw = previous ?: return
        val transaction = read("$key.commit") ?: return
        val next = DraftSession.afterCopy(storage, raw, transaction, hash, job) ?: return
        synchronized(preferences) {
            if (read(key) != raw || read("$key.commit") != transaction) return
            check(preferences.edit().putString(key, next).remove("$key.commit").commit())
            if (job != null && next != raw) observers.forEach { it(key) }
        }
    }

    // An open tool must reload its own slot after recovery, even if the source
    // URI and revision did not change. Ordinary save callbacks own their UI.
    @Volatile private var invalidated = false
    fun watchRecovery(refresh: () -> Unit): () -> Unit {
        val listener: (String) -> Unit = { changed ->
            if (changed == key) {
                invalidated = true
                refresh()
            }
        }
        synchronized(preferences) {
            observers.add(listener)
            if (read(key) != previous) listener(key)
        }
        return { observers.remove(listener) }
    }

    companion object {
        private val observers = java.util.concurrent.CopyOnWriteArraySet<(String) -> Unit>()
        private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).digestHex()
        private fun store(app: Context, uri: String) =
            app.getSharedPreferences("drawing-drafts-" + digest(uri), Context.MODE_PRIVATE)

        // Recovery may run after the destination draft has already changed.
        // Acknowledge the source only. Never replay the fork into the destination.
        fun acknowledgePublished(app: Context, source: Uri, hash: String, job: String) {
            val uri = app.drawingStorageKey(source)
            val prefs = store(app, uri)
            for (mutation in DraftMutation.values()) {
                val key = digest(uri + "\n" + mutation.slot)
                val text = prefs.getString("$key.commit", null) ?: continue
                val commit = runCatching { JSONObject(text) }.getOrNull() ?: continue
                if (commit.optString("job") != job || commit.optString("to") != hash) continue
                val binding = DraftBinding(source.toString(), commit.getString("from"), commit.getString("frame"))
                DraftJournal(app, binding, mutation.slot).acknowledgeCopy(hash, job)
            }
        }

        fun copySlots(app: Context, binding: DraftBinding, slots: List<String>, uri: String, forkHash: String? = null) {
            val journals = slots.map { DraftJournal(app, binding, it) }
            val destination = app.drawingStorageKey(Uri.parse(uri))
            if (destination == journals.first().storage.uri) return
            val editor = store(app, destination).edit()
            // Publish all slots in one preferences edit only after every envelope fits.
            journals.forEach { it.stageCopy(destination, editor) }
            check(editor.commit()) { "Taslak yeni kayıt konumuna aktarılamadı." }
            if (forkHash != null) journals.forEach { it.acknowledgeCopy(forkHash) }
        }
    }
    fun write(state: JSONObject): Boolean {
        val next = runCatching { DraftSession.wrap(storage, state) }.recoverCatching { failure ->
            // Optional history must never displace the actual draft at the size limit.
            if (slotName != "pen" || !(state.has("penUndo") || state.has("penAdds"))) throw failure
            state.remove("penUndo")
            runCatching { DraftSession.wrap(storage, state) }.getOrElse {
                state.remove("penAdds")
                DraftSession.wrap(storage, state)
            }
        }.getOrElse {
            if (slotName != "pen" && !sizeWarningShown) {
                sizeWarningShown = true
                android.widget.Toast.makeText(app, ui("Taslak kurtarma sınırına ulaşıldı. Değişiklikleri DWG’ye kaydedin."), android.widget.Toast.LENGTH_LONG).show()
            }
            return false
        }
        if (next == previous) return true
        val editor = preferences.edit()
        if (retainPrevious(editor)) {
            val message = ui("Eski taslak korundu. Aynı dosya sürümünü açtığınızda geri gelir.")
            android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show()
        }
        synchronized(preferences) {
            if (invalidated) return false
            previous = next
            editor.putString(key, next).apply()
        }
        return true
    }
}

@Composable
internal fun rememberDraftJournal(binding: DraftBinding?, slot: String): DraftJournal? {
    val context = LocalContext.current
    var recovery by remember(binding?.uri, slot) { mutableIntStateOf(0) }
    val journal = remember(binding, slot, recovery) { binding?.let { DraftJournal(context, it, slot, recovery) } }
    DisposableEffect(journal) {
        val stop = journal?.watchRecovery { recovery++ }
        onDispose { stop?.invoke() }
    }
    return journal
}
