package com.opencadcloud.bench

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject
import java.security.MessageDigest

/** Small draft-only journal; persistence never includes drawing geometry. */
internal class DraftJournal(context: Context, val binding: DraftBinding, slot: String) {
    private val app = context.applicationContext
    private var sizeWarningShown = false
    private val slotName = slot
    // Updating one drawing must not rewrite every other drawing's journal. Read the old
    // global file only when a slot or archived revision has not yet been migrated.
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).digestHex()
    private fun store(uri: String) =
        app.getSharedPreferences("drawing-drafts-" + digest(uri), Context.MODE_PRIVATE)
    private val preferences = store(binding.uri)
    private val legacy by lazy { app.getSharedPreferences("drawing-drafts", Context.MODE_PRIVATE) }
    private val key = digest(binding.uri + "\n" + slot)
    private fun read(name: String) = preferences.getString(name, null) ?: legacy.getString(name, null)
    private var previous: String? = read(key)

    fun restore(): JSONObject? = DraftSession.recover(binding, previous, read("$key.commit")) {
        read("$key.recovery.${binding.revision}")
    }

    // A pre-marker stroke is eligible only when the verified transaction for
    // this URI and file revision contains the exact original world geometry.
    fun committedPen(): List<PenStroke> = runCatching {
        val commit = JSONObject(read("$key.commit") ?: return emptyList())
        val original = JSONObject(previous ?: return emptyList())
        if (slotName != "pen" || commit.getString("to") != binding.revision ||
            commit.getString("from") != original.getString("revision") ||
            original.getString("uri") != binding.uri) return emptyList()
        val frame = original.getString("frame").drawingFrame() ?: return emptyList()
        restorePen(commit.optJSONObject("clearCurrent")).map { stroke ->
            stroke.copy(points = stroke.points.map {
                MeasurePoint(frame[0] + it.x * frame[2], frame[1] + it.y * frame[2])
            }, widths = stroke.widths?.map { it * frame[2] })
        }
    }.getOrDefault(emptyList())

    private fun retainPrevious(editor: SharedPreferences.Editor): Boolean {
        val raw = previous ?: return false
        if (DraftSession.restore(binding, raw, read("$key.commit")) != null) return false
        val revision = runCatching { JSONObject(raw).getString("revision") }.getOrDefault("unknown")
        editor.putString("$key.recovery.$revision", raw)
        return true
    }
    // Called on the writer worker before publishing the verified DWG, covering a crash before UI acknowledgement.
    fun prepareCommit(nextRevision: String, submitted: List<MarkupDraft>) {
        val transaction = JSONObject().put("from", binding.revision).put("to", nextRevision)
            .put("submitted", org.json.JSONArray().also { a -> submitted.forEach { a.put(DraftSession.markup(it)) } })
        check(commitTransaction(transaction)) {
            "Taslak kurtarma kaydı yazılamadı; DWG değiştirilmedi."
        }
    }
    fun prepareCurrentCommit(nextRevision: String, mutation: DraftMutation, handle: Long) {
        require(mutation.slot == slotName)
        val state = restore() ?: JSONObject()
        val fields = mutation.consumedFields(handle, state.optJSONObject("command")?.optLong("handle"))
        if (fields.isEmpty()) return prepareCommit(nextRevision, emptyList())
        val snapshot = JSONObject()
        fields.forEach { if (state.has(it)) snapshot.put(it, state.get(it)) }
        val transaction = JSONObject().put("from", binding.revision).put("to", nextRevision)
            .put("submitted", org.json.JSONArray()).put("clearCurrent", snapshot)
        check(commitTransaction(transaction)) {
            "Taslak kurtarma kaydı yazılamadı; DWG değiştirilmedi."
        }
    }
    private fun commitTransaction(transaction: JSONObject): Boolean {
        val editor = preferences.edit()
        // Fold the previous verified publication before replacing its acknowledgement.
        // Inactive tools may remain unopened across several saves of the same drawing.
        restore()?.let {
            retainPrevious(editor)
            editor.putString(key, DraftSession.wrap(binding, it))
        }
        return editor.putString(key + ".commit", transaction.toString()).commit()
    }
    fun copyTo(uri: String) {
        val target = digest(uri + "\n" + slotName)
        val editor = store(uri).edit()
        read(key)?.let { raw ->
            editor.putString(target, JSONObject(raw).put("uri", uri).toString())
        }
        read("$key.commit")?.let { editor.putString("$target.commit", it) }
        check(editor.commit()) { "Taslak yeni kayıt konumuna aktarılamadı." }
    }
    fun write(state: JSONObject) {
        val next = runCatching { DraftSession.wrap(binding, state) }.getOrElse {
            if (!sizeWarningShown) {
                sizeWarningShown = true
                android.widget.Toast.makeText(app, ui("Taslak kurtarma sınırına ulaşıldı. Değişiklikleri DWG’ye kaydedin."), android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        if (next == previous) return
        val editor = preferences.edit()
        if (retainPrevious(editor)) {
            val message = ui("Eski taslak korundu. Aynı dosya sürümünü açtığınızda geri gelir.")
            android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show()
        }
        previous = next
        editor.putString(key, next).apply()
    }
}

@Composable
internal fun rememberDraftJournal(binding: DraftBinding?, slot: String): DraftJournal? {
    val context = LocalContext.current
    return remember(binding, slot) { binding?.let { DraftJournal(context, it, slot) } }
}
