package com.opencadcloud.bench

import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentIdentityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun editsDuringStagingCannotBeOverwrittenByAnOlderSnapshot() {
        val root = temporary.newFolder()
        val store = LocalDrawings(root)
        val a = store.save("one.dwg") { "AC1027-original".byteInputStream() }.drawing.file
        val b = store.save("one.dwg", reuse = false) { a.inputStream() }.drawing.file
        assertNotEquals(a, b)
        a.writeText("AC1027-new")
        val result = runCatching {
            RecentDrawings(root).rememberVersion(a.name, b, CadTextGlyphs.sha256(b), listOf(b, a), a)
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals("AC1027-new", a.readText())
        assertEquals("AC1027-original", b.readText())
    }

    @Test fun externalReplacementInvalidatesTheImportDirectoryHash() {
        val store = LocalDrawings(temporary.newFolder())
        val data = "AC1027-original".toByteArray()
        val saved = store.save("plan.dwg") { data.inputStream() }.drawing.file
        saved.writeText("AC1027-modified")
        val restored = store.save("plan.dwg") { data.inputStream() }
        assertTrue(restored.added)
        assertNotEquals(saved, restored.drawing.file)
        assertArrayEquals(data, restored.drawing.file.readBytes())
        assertEquals("AC1027-modified", saved.readText())
    }

    @Test fun equalSnapshotsRemainBoundToIndependentDestinations() {
        val root = temporary.newFolder()
        val a = LocalDrawings(root).save("a.dwg") { "AC1027-original".byteInputStream() }.drawing.file
        val b = a.copyTo(a.resolveSibling("b.dwg"))
        val history = RecentDrawings(root)
        val hash = CadTextGlyphs.sha256(a)
        assertEquals(b, history.rememberVersion("b.dwg", b, hash, listOf(b)).file)
        assertEquals(a, history.rememberVersion("a.dwg", a, hash, listOf(a)).file)
    }

    @Test fun previousAccountTabsAreRemovedIncludingSnapshotAliases() {
        val tabs = DocumentTabs().opened(DocumentTab("local","local","plan"))
            .opened(DocumentTab("accountA","snapshot","other"))
        val filtered = tabs.filterSources { it != "accountA" }
        assertEquals("local", filtered.active)
        assertEquals(1, filtered.items.size)
        assertTrue(filtered.filterSources { false }.items.isEmpty())
    }

    @Test fun clearingHistoryOnlyTouchesAccessibleFiles() {
        val root = temporary.newFolder()
        val first = LocalDrawings(root).save("a.dwg") { "AC1027-A".byteInputStream() }.drawing.file
        val second = LocalDrawings(root).save("b.dwg") { "AC1027-B".byteInputStream() }.drawing.file
        val history = RecentDrawings(root)
        history.clearHistory { it == first }
        assertEquals(listOf(second), history.list().map { it.file })
        assertTrue(first.isFile)
    }
}
