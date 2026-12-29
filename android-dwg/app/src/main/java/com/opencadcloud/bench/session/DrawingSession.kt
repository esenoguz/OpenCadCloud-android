package com.opencadcloud.bench.session

import com.opencadcloud.bench.DraftBinding
import org.json.JSONArray

/** Only the main thread starts or cancels requests. Workers read one atomic identity. */
internal class DrawingRequests {
    internal data class Request(val serial: Int, val uri: String)

    @Volatile private var current = Request(0, "")
    val serial get() = current.serial
    // Only the main thread arms and consumes a published frame. A surface
    // recreation can otherwise finish a newer request during URI resolution.
    private var awaitingFrame: Request? = null

    fun published(request: Request) {
        if (accepts(request)) awaitingFrame = request
    }

    fun consumeFrame(): Boolean {
        if (awaitingFrame !== current) return false
        awaitingFrame = null
        return true
    }

    fun begin(uri: String): Request {
        val request = Request(serial + 1, uri)
        current = request
        return request
    }

    fun cancel() {
        current = Request(serial + 1, "")
    }

    fun accepts(request: Request): Boolean = current === request
}

/** Pending tabs become visible in the committed list only after the first usable frame. */
internal data class DrawingSession(
    val tabs: DocumentTabs = DocumentTabs(),
    val binding: DraftBinding? = null,
    val openingTab: Boolean = false,
    val switchingTo: String? = null,
    private val replacing: String? = null,
    private val previousKey: String? = null,
    val awaitingSavedFrame: Boolean = false,
) {
    val displayedTabs get() = switchingTo?.let { tabs.copy(active = it) } ?: tabs

    fun existing(key: String, source: String): DocumentTab? =
        tabs.items.firstOrNull { it.key == key || it.source == source }

    fun opening(existing: String?, replace: String?, displayedKey: String? = null) =
        copy(openingTab = true, switchingTo = existing, replacing = replace,
            previousKey = displayedKey?.takeIf { it == tabs.active && it != existing })

    // Recheck membership after access changes. A restored tab or the neighbor
    // selected by close() may itself be the failed target.
    val recoveryTab get() = tabs.current?.takeIf { it.key == previousKey }

    fun finishOpening() = copy(openingTab = false, switchingTo = null, replacing = null, previousKey = null)

    // A verified save can move the durable copy. Restore that copy even if
    // Android recreates the activity before the replacement frame arrives.
    fun committed(tab: DocumentTab, revision: DraftBinding?) = copy(
        tabs = tabs.opened(tab, tabs.active),
        binding = revision,
        awaitingSavedFrame = true,
    )

    fun presented(tab: DocumentTab, quiet: Boolean): DrawingSession {
        val slot = if (quiet) tabs.active else replacing
        return finishOpening().copy(tabs = tabs.opened(tab, slot), awaitingSavedFrame = false)
    }

    // Saving bytes and displaying their replacement scene are separate events.
    // Only the displayed revision can be shared or queued by a pending UI action.
    fun canContinueSave(target: String, hash: String, requestedSession: Long, currentSession: Long) =
        !awaitingSavedFrame && binding?.uri == target && binding.revision == hash && requestedSession == currentSession

    fun close(key: String) = copy(tabs = tabs.without(key))

    val keepPreviousFrame get() = openingTab && replacing == null
}

// Keep verified sources, not render scenes. A slot is replaced only after a successful frame.
internal data class DocumentTab(val key: String, val source: String, val name: String, val tone: Int = 0)

internal data class DocumentTabs(
    val items: List<DocumentTab> = emptyList(),
    val active: String? = null,
) {
    val shown get() = items.size > 1
    val current get() = items.firstOrNull { it.key == active }

    fun filterSources(allowed: (String) -> Boolean): DocumentTabs {
        val visible = items.filter { allowed(it.source) && allowed(it.key) }
        val selected = active?.takeIf { key -> visible.any { it.key == key } }
        return DocumentTabs(visible, selected ?: visible.firstOrNull()?.key)
    }

    fun opened(tab: DocumentTab, replace: String? = null): DocumentTabs {
        val index = items.indexOfFirst { it.key == tab.key || it.source == tab.source }
        val slot = if (index >= 0) index else items.indexOfFirst { it.key == replace }
        val next = items.toMutableList()
        val occupied = items.mapTo(hashSetOf()) { it.tone }
        val tone = items.getOrNull(slot)?.tone ?: (0..items.size).first { it !in occupied }
        val entry = tab.copy(tone=tone)
        if (slot < 0) next.add(entry) else next[slot] = entry
        return DocumentTabs(next, tab.key)
    }

    fun without(key: String): DocumentTabs {
        val index = items.indexOfFirst { it.key == key }
        if (index < 0) return this
        val next = items.filterNot { it.key == key }
        if (next.isEmpty()) return DocumentTabs()
        return copy(items = next, active = if (active == key) next[minOf(index,next.lastIndex)].key else active)
    }

    fun encode(): String = JSONArray().put(active.orEmpty()).put(shown).also { json ->
        items.forEach { json.put(JSONArray(listOf(it.key,it.source,it.name,it.tone))) }
    }.toString()

    companion object {
        fun restore(value: String?): DocumentTabs = runCatching {
            val json = JSONArray(value ?: return DocumentTabs())
            val items = (2 until json.length()).map {
                val row = json.getJSONArray(it)
                DocumentTab(row.getString(0), row.getString(1), row.getString(2),row.optInt(3,it-2))
            }
            DocumentTabs(items, json.getString(0).ifEmpty { null })
        }.getOrDefault(DocumentTabs())
    }
}
