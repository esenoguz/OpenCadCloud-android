package com.opencadcloud.bench

import org.json.JSONArray

/** Validation shared by the action and the durable outbox. Draft binding is immutable. */
internal object RecordWorkflow {
    fun merge(
        local: List<LocalRecord>,
        remote: List<LocalRecord>,
        authoritative: Boolean,
    ): List<LocalRecord> {
        val retained = local.filter { it.phase != "synced" || it.kind == "Not" || !authoritative }
        return retained +
            remote.filter { server ->
                retained.none {
                    it.remote == server.remote &&
                        it.project == server.project &&
                        it.kind == server.kind
                }
            }
    }

    fun canSave(kind: String, fields: Map<String, String>, owner: String): Boolean {
        if (fields["Başlık"].isNullOrBlank()) return false
        if (kind == "Not") return true
        return (fields["_owner"].isNullOrBlank() || fields["_owner"] == owner) &&
            (!fields.containsKey("_drawing") ||
                (fields["_pinX"]?.toDoubleOrNull()?.isFinite() == true &&
                    fields["_pinY"]?.toDoubleOrNull()?.isFinite() == true))
    }

    fun canSend(kind: String, fields: Map<String, String>, owner: String): Boolean =
        canSave(kind, fields, owner) &&
            owner.isNotBlank() &&
            !fields["_project"].isNullOrBlank() &&
            (!fields.containsKey("_drawing") || !fields["_version"].isNullOrBlank()) &&
            runCatching { JSONArray(fields["_assignments"] ?: "[]").length() == 1 }
                .getOrDefault(false)
}

@androidx.compose.runtime.Composable
internal fun rememberRecordDraft(
    key: String
): androidx.compose.runtime.snapshots.SnapshotStateMap<String, String> {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences =
        androidx.compose.runtime.remember {
            context.getSharedPreferences("record-drafts", android.content.Context.MODE_PRIVATE)
        }
    val values =
        androidx.compose.runtime.remember(key) {
            androidx.compose.runtime.mutableStateMapOf<String, String>().apply {
                val saved =
                    runCatching { org.json.JSONObject(preferences.getString(key, "{}")!!) }
                        .getOrDefault(org.json.JSONObject())
                saved.keys().forEach { put(it, saved.getString(it)) }
            }
        }
    val snapshot = org.json.JSONObject(values.toMap()).toString()
    androidx.compose.runtime.SideEffect { preferences.edit().putString(key, snapshot).apply() }
    return values
}
