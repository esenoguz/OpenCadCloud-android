package com.opencadcloud.bench.session

import com.opencadcloud.bench.DraftBinding
import org.json.JSONArray

/** Only the main thread starts or cancels requests. Workers read one atomic identity. */
internal class DrawingRequests {
    internal data class Request(val serial: Int, val uri: String)

    @Volatile private var current = Request(0, "")
    val serial get() = current.serial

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
) {
    val displayedTabs get() = switchingTo?.let { tabs.copy(active = it) } ?: tabs

    fun existing(key: String, source: String): DocumentTab? =
        tabs.items.firstOrNull { it.key == key || it.source == source }

    fun opening(existing: String?, replace: String?) =
        copy(openingTab = true, switchingTo = existing, replacing = replace)

    fun finishOpening() = copy(openingTab = false, switchingTo = null, replacing = null)

    fun presented(tab: DocumentTab, quiet: Boolean): DrawingSession {
        val slot = if (quiet) tabs.active else replacing
        return finishOpening().copy(tabs = tabs.opened(tab, slot))
    }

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
