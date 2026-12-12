package com.opencadcloud.bench

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject
import java.security.MessageDigest

/** Small draft-only journal; persistence never includes drawing geometry. */
internal class DraftJournal(context: Context, val binding: DraftBinding, slot: String) {
    private val app = context.applicationContext
    private var sizeWarningShown = false
    private val slotName = slot
    private val preferences = context.applicationContext.getSharedPreferences("drawing-drafts", Context.MODE_PRIVATE)
    private val key = MessageDigest.getInstance("SHA-256").digest((binding.uri + "\n" + slot).toByteArray())
        .joinToString("") { "%02x".format(it) }
    private var previous: String? = preferences.getString(key, null)
    fun restore(): JSONObject? = DraftSession.restore(binding, previous, preferences.getString(key + ".commit", null))
    // Called on the writer worker before publishing the verified DWG, covering a crash before UI acknowledgement.
    fun prepareCommit(nextRevision: String, submitted: List<MarkupDraft>) {
        val transaction = JSONObject().put("from", binding.revision).put("to", nextRevision)
            .put("submitted", org.json.JSONArray().also { a -> submitted.forEach { a.put(DraftSession.markup(it)) } })
        check(commitTransaction(transaction)) {
            "Taslak kurtarma kaydı yazılamadı; DWG değiştirilmedi."
        }
    }
    fun prepareCurrentCommit(nextRevision: String, fields: List<String>) {
        val state = restore() ?: JSONObject()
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
        restore()?.let { editor.putString(key, DraftSession.wrap(binding, it)) }
        return editor.putString(key + ".commit", transaction.toString()).commit()
    }
    fun copyTo(uri: String) {
        val target = MessageDigest.getInstance("SHA-256").digest((uri + "\n" + slotName).toByteArray())
            .joinToString("") { "%02x".format(it) }
        val editor = preferences.edit()
        preferences.getString(key, null)?.let { raw ->
            editor.putString(target, JSONObject(raw).put("uri", uri).toString())
        }
        preferences.getString(key + ".commit", null)?.let { editor.putString(target + ".commit", it) }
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
        if (previous != null && restore() == null) {
            // Retain incompatible drafts instead of silently replacing the only recovery copy.
            val version = runCatching { JSONObject(previous!!).getString("revision") }.getOrDefault("unknown")
            editor.putString("$key.recovery.$version", previous)
            android.widget.Toast.makeText(app, ui("Dosya değiştiği için eski taslak uygulanmadı; kurtarma kopyası korundu."), android.widget.Toast.LENGTH_LONG).show()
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
