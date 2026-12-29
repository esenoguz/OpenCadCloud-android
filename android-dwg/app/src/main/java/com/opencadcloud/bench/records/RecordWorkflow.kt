package com.opencadcloud.bench

import org.json.JSONArray

/** Validation shared by the action and the durable outbox. Draft binding is immutable. */
internal object RecordWorkflow {
    // A RAM tab cannot borrow a project from a different drawing with equal bytes.
    // Look up exact URIs only, preferring an existing link on the displayed source.
    fun ramPin(source: DraftBinding, saved: DraftBinding?, owner: String,
               lookup: (String) -> Map<String, String>): Pair<DraftBinding, Map<String, String>>? {
        if (owner.isBlank()) return null
        val original = lookup(source.uri)
        if (confirmedPin(original, owner, source)) return source to original
        if (original.isNotEmpty() || saved == null || saved.uri == source.uri ||
            saved.revision != source.revision || saved.frame != source.frame) return null
        val copy = lookup(saved.uri)
        return if (confirmedPin(copy, owner, saved)) saved to copy else null
    }

    fun confirmedPin(link: Map<String, String>, owner: String, binding: DraftBinding): Boolean =
        canOpenPinnedRecord(link - "_queuedHash", owner, binding.revision)

    fun canOpenPinnedRecord(link: Map<String, String>, owner: String, revision: String): Boolean =
        owner.isNotBlank() && link["_owner"] == owner && revision.isNotBlank() &&
            !link["_project"].isNullOrBlank() &&
            (link["_queuedHash"] == revision ||
                (!link["_version"].isNullOrBlank() && link["_syncedHash"] == revision))

    // Only an unlinked device drawing may create a standalone item. Never detach a
    // pending or changed cloud drawing from the version that owns its coordinates.
    fun bindPin(draft: MutableMap<String, String>, link: Map<String, String>, owner: String, name: String) {
        val space = link["_project"]?.takeIf { it.isNotBlank() } ?: "personal"
        if (draft["_project"] != space)
            listOf("Şirket", "Tür", "Konum", "Atananlar", "_assignments").forEach { draft.remove(it) }
        listOf("_version", "_fileVersion", "_syncedHash", "_localPin").forEach { draft.remove(it) }
        draft["_project"] = space
        draft.putAll(link)
        if (link.isEmpty()) draft["_localPin"] = "true"
        else if (draft["_sourceHash"].isNullOrBlank() || draft["_sourceHash"] != link["_syncedHash"])
            draft.remove("_version")
        if (space == "personal" && owner.isNotBlank()) {
            draft["_assignments"] = JSONArray().put(
                org.json.JSONObject().put("type", "user").put("id", owner)
            ).toString()
            draft["Atananlar"] = name
        }
    }

    fun standalone(fields: Map<String, String>) =
        fields["_project"] == "personal" && fields["_localPin"] == "true" &&
            fields["_version"].isNullOrBlank()

    fun merge(
        local: List<LocalRecord>,
        remote: List<LocalRecord>,
        authoritative: Boolean,
    ): List<LocalRecord> {
        val retained = local.filter { it.phase != "synced" || it.kind == "Not" || !authoritative }
        val links = local.filter { it.remote.isNotBlank() }
            .associateBy { Triple(it.project, it.kind, it.remote) }
        return retained +
            remote.filter { server ->
                retained.none {
                    it.remote == server.remote &&
                        it.project == server.project &&
                        it.kind == server.kind && it.owner == server.owner
                }
            }.map { server ->
                // Keep selection stable when a list row switches between server and outbox.
                val link = links[Triple(server.project, server.kind, server.remote)]
                if (link == null || link.owner != server.owner) server
                else server.copy(id = link.id, fields = link.fields + server.fields, uploaded = link.uploaded)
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
            (!fields.containsKey("_drawing") || standalone(fields) || !fields["_version"].isNullOrBlank()) &&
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
