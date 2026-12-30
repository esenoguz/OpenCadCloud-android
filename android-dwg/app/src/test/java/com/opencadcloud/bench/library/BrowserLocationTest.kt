package com.opencadcloud.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserLocationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun cloudPathFollowsTheCurrentListingAndRejectsBrokenChains() {
        val parent = CloudFolder("new", "root", "Renamed")
        val child = CloudFolder("leaf", parent.id, "Sheet")
        assertEquals(listOf(parent, child), browserFolderPath(listOf(child, parent), child.id))
        assertTrue(browserFolderPath(listOf(child), child.id).isEmpty())
        assertTrue(browserFolderPath(listOf(child, parent.copy(parent = child.id)), child.id).isEmpty())
        assertTrue(browserFolderPath(listOf(parent), "root").isEmpty())
    }

    @Test fun localPathStopsAtTheLastAvailableLibraryFolder() {
        val root = temp.newFolder("drawings").canonicalFile
        val parent = temp.newFolder("drawings", "Floor 1").canonicalFile
        val child = temp.newFolder("drawings", "Floor 1", "Plan").canonicalFile
        assertEquals(listOf(parent, child), localFolderPath(root, "Floor 1/Plan"))
        assertEquals(listOf(parent), localFolderPath(root, "Floor 1/Deleted"))
        assertTrue(localFolderPath(root, "../drawings").isEmpty())
        val hidden = "a".repeat(64)
        temp.newFolder("drawings", hidden)
        assertTrue(localFolderPath(root, hidden).isEmpty())
    }
}
