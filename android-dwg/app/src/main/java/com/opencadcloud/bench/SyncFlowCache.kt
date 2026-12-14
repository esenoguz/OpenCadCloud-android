package com.opencadcloud.bench

internal data class SyncFlowRecord(
    val id: String,
    val name: String,
    val state: String,
    val error: String,
    val updated: Long,
    val bytes: Long,
    val operation: String,
)

/** Owned by the visible flow page. Caller holds the index lock. */
internal class SyncFlowCache {
    private var revision = -1L
    private var owner: String? = null
    private var records = emptyList<SyncFlowRecord>()
    private var rendered = emptyList<SyncFlowEntry>()
    private var active = emptySet<String>()
    private var percentages = emptyMap<String, Int>()

    fun snapshot(
        generation: Long,
        account: String?,
        sending: Set<String>,
        progress: Map<String, Int>,
        read: () -> List<SyncFlowRecord>,
    ): List<SyncFlowEntry> {
        val changed = generation != revision || owner != account
        if (!changed && sending == active && progress == percentages) return rendered
        if (changed) {
            records = if (account == null) emptyList() else read()
            owner = account
            revision = generation
        }
        active = sending
        percentages = progress
        rendered = records.map { row ->
            SyncFlowEntry(row.id, row.name, if (row.id in sending) "uploading" else row.state,
                row.error, row.updated, row.bytes,
                progress[row.operation] ?: if (row.state == "synced") 100 else 0)
        }
        return rendered
    }
}
