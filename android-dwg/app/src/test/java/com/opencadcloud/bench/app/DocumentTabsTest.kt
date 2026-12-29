package com.opencadcloud.bench

import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs
import org.junit.Assert.*
import org.junit.Test

class DocumentTabsTest {
    private fun tab(n: Int) = DocumentTab("folder$n/a.dwg", "cache/$n", "a.dwg")

    @Test fun stripFollowsOpenCountEvenAfterRestoringLegacyState() {
        val pair = DocumentTabs().opened(tab(1)).opened(tab(2))
        for (closed in pair.items) {
            val single = pair.without(closed.key)
            assertFalse(single.shown)
            val legacy = org.json.JSONArray(single.encode()).put(1, true)
            assertFalse(DocumentTabs.restore(legacy.toString()).shown)
            assertFalse(single.opened(tab(3),single.active).shown)
            assertTrue(single.opened(closed).shown)
        }
    }

    @Test fun repeatedSourceAndDestinationOnlyActivate() {
        val state = DocumentTabs().opened(tab(1)).opened(tab(2))
        assertTrue(state.shown)
        assertEquals(2, state.items.size)
        assertEquals(2, state.opened(tab(1)).items.size)
        assertEquals(2, state.opened(tab(1).copy(key="alias")).items.size)
        assertEquals(2, state.opened(tab(1).copy(source="new snapshot")).items.size)
        assertEquals(tab(1).key, state.opened(tab(1)).active)
    }

    @Test fun replaceAndCloseDoNotRecolorSurvivors() {
        val tabs = (1..6).fold(DocumentTabs()) { acc,n -> acc.opened(tab(n)) }
        val state = tabs.opened(tab(2)).opened(tab(7), tab(2).key)
        assertEquals(6,state.items.size)
        assertEquals(tab(7).key,state.items[1].key)
        val next = state.without(tab(7).key)
        assertEquals(tab(3).key,next.active)
        assertEquals(tabs.items[2],next.current)
        assertEquals(next.active,next.without(tab(1).key).active)
        val more = next.opened(tab(8))
        assertEquals(6,more.items.map { it.tone }.distinct().size)
        assertEquals(more, DocumentTabs.restore(more.encode()))
        assertEquals(DocumentTabs(), more.items.fold(more) { acc,t -> acc.without(t.key) })
    }
}
