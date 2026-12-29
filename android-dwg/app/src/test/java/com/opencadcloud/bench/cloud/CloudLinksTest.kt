package com.opencadcloud.bench

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudLinksTest {
    @Test fun sharePathsSupportBothServerGenerations() {
        val key = "aB_-" + "0".repeat(18)
        assertTrue(validSharePath("/" + key.take(15)))
        assertTrue(validSharePath("/" + key))
        assertTrue(validSharePath("/share/main/" + "A".repeat(43)))
        assertTrue(validSharePath("/share/" + "b".repeat(32) + "/main/" + "A".repeat(43)))
        for (path in listOf("/" + key.dropLast(1), "/" + key + "0", "//" + key, "/" + key + "?x"))
            assertFalse(validSharePath(path))
    }

    private val base = CloudDrawing("a".repeat(32), "v1", "Plan.dwg", 123L, 1, 1000L, "child")

    private fun link() = JSONObject()
        .put("account", "A").put("project", "p").put("folder", "child")
        .put("uri", "original").put("name", "Plan.dwg").put("operation", "submit")

    @Test fun sameNameDoesNotAuthorizeAnUpdateEvenForLegacyPendingRows() {
        val row = link()
        assertNull(matchingDrawing(listOf(base), "Different.dwg"))
        assertEquals(base, matchingDrawing(listOf(base), "plan.DWG"))
        assertFalse(row.uploadMetadata().has("fileId"))
        row.put("fileId", base.id).put("baseVersion", base.version)
        val metadata = row.uploadMetadata()
        assertFalse(metadata.has("fileId"))
        assertFalse(metadata.has("baseVersion"))
        assertEquals("submit", metadata.getString("operation"))
        assertThrows(IllegalStateException::class.java) {
            matchingDrawing(listOf(base, base.copy(id = "other")), "Plan.dwg")
        }
    }

    @Test fun approvalIsPinnedToTheDisplayedVersionAcrossRetryAndRestart() {
        val row = link()
        row.approveRevision(base)
        val serverNow = base.copy(version = "v2", number = 2)
        val restarted = JSONObject(row.toString())
        assertNotEquals(serverNow.version, restarted.uploadMetadata().getString("baseVersion"))
        assertEquals("v1", restarted.uploadMetadata().getString("baseVersion"))
        assertEquals(base.id, restarted.uploadMetadata().getString("fileId"))
        restarted.recordCloudVersion(serverNow, "updated")
        assertFalse(restarted.has("approvedRevision"))
        assertEquals("v2", restarted.uploadMetadata().getString("baseVersion"))
    }

    @Test fun renameRequiresADifferentPlainDwgName() {
        for (name in listOf("PLAN.dwg", " .dwg", "../x.dwg", "x.dxf", "x\\y.dwg", "q\n.dwg"))
            assertFalse(name, validNewDrawingName(name, "Plan.dwg"))
        assertTrue(validNewDrawingName("İkinci plan.DWG", "Plan.dwg"))
    }

    @Test fun offlineSubfolderIsVisibleWithoutAnOnlineListingAndIsScopedToOwner() {
        val row = link().put("fileId", base.id)
        row.recordCloudVersion(base, "digest")
        val rows = JSONArray().put(row).put(link().put("fileId", "missing").put("uri", "gone"))
        fun browse(account: String, project: String, folder: String) =
            offlineDrawings(JSONArray(rows.toString()), account, project, folder) {
                if (it == "original") 123L else null
            }
        assertEquals(listOf(base), browse("A", "p", "child"))
        assertTrue(browse("A", "p", "root").isEmpty())
        assertTrue(browse("B", "p", "child").isEmpty())
        assertTrue(browse("A", "q", "child").isEmpty())
        assertTrue(browse("", "p", "child").isEmpty())
    }

    @Test fun firstUploadApprovalIsNotAnOfflineCopyUntilTheServerConfirmsIt() {
        val pending = link().put("state", "pending").apply { approveRevision(base) }
        val legacy = link().put("fileId", base.id).put("baseVersion", base.version)
        val rows = JSONArray().put(legacy).put(pending)
        fun browse() = offlineDrawings(rows, "A", "p", "child") { 123L }
        assertTrue(browse().isEmpty())
        pending.put("state", "conflict")
        assertTrue(browse().isEmpty())
        assertEquals(base.version, pending.uploadMetadata().getString("baseVersion"))
        legacy.recordCloudVersion(base, "digest")
        assertEquals(listOf(base), browse())
    }

    @Test fun newHeadReplacesMetadataAndNeverInheritsThePreviousTimestamp() {
        val row = link()
        row.recordCloudVersion(base, "hash1")
        val next = base.copy(
            version = "v2", number = 2, created = 2000L, folder = "moved", size = 456L,
        )
        row.recordCloudVersion(next, "hash2")
        assertEquals("v2", row.getString("baseVersion"))
        assertEquals("hash2", row.getString("syncedHash"))
        assertEquals("moved", row.getString("folder"))
        assertEquals(456L, row.getLong("bytes"))
        assertEquals(2, row.getInt("versionNumber"))
        assertEquals(2000L, row.getLong("uploadedAt"))
        row.recordCloudVersion(next.copy(number = null, created = null), "hash2")
        assertEquals(2, row.getInt("versionNumber"))
        row.recordCloudVersion(next.copy(version = "v3", number = null, created = null), "hash3")
        assertFalse(row.has("versionNumber"))
        assertFalse(row.has("uploadedAt"))
    }

    @Test fun lightweightHeadUsesItsExactVersionWhenTheListingIsNewer() {
        val client = GatewayClient("https://test.invalid") { url ->
            val data = when (url.path) {
                "/api/file-sync/${base.id}" -> JSONObject()
                    .put("id", base.id).put("name", base.name).put("version", "v2")
                    .put("folder", "moved").put("size", 321)
                "/api/files" -> {
                    assertEquals("folder=moved", url.query)
                    val versions = JSONArray()
                    for (n in listOf(3, 2)) versions.put(JSONObject()
                        .put("id", "v$n").put("number", n).put("created", "2026-12-0${n}T12:00:00Z"))
                    JSONObject().put("files", JSONArray().put(
                        JSONObject().put("id", base.id).put("versions", versions)))
                }
                else -> error(url.path)
            }
            response(url, data)
        }
        val head = client.syncHead("p", base.id)
        val enriched = client.versionDetails("p", head)
        assertEquals(2, enriched.number)
        assertEquals(java.time.Instant.parse("2026-12-02T12:00:00Z").toEpochMilli(), enriched.created)
        assertEquals("v2", enriched.version)
        assertEquals(321L, enriched.size)
    }

    @Test fun cloudStorageDeniesUnknownOriginalsButLeavesLocalFilesAlone() {
        val root = File("drawing-sync").canonicalFile
        val original = File(root, "owned.dwg")
        val owned = setOf(original)
        assertTrue(allowsOriginal(root, original, owned))
        assertFalse(allowsOriginal(root, original, emptySet()))
        assertFalse(allowsOriginal(root, File(root, "other.dwg"), owned))
        assertTrue(allowsOriginal(root, File("drawings/local.dwg"), emptySet()))
    }

    @Test fun removingFolderRetainsOverlappingSelectionsInBothDirections() {
        val folders = listOf(
            CloudFolder("parent", "root", "P"), CloudFolder("child", "parent", "C"),
            CloudFolder("leaf", "child", "L"), CloudFolder("sibling", "parent", "S"),
            CloudFolder("other", "root", "O"),
        )
        assertEquals(setOf("parent", "sibling"), uncoveredFolders(folders, "parent", setOf("child")))
        assertTrue(uncoveredFolders(folders, "child", setOf("parent")).isEmpty())
        assertEquals(setOf("child", "leaf"), uncoveredFolders(folders, "child", setOf("other")))
    }

    @Test fun interruptedRemovalHandlesDeletedFoldersAndPreservesMovedOrReselectedChildren() {
        val prior = JSONObject().put("parent", "root").put("child", "parent")
            .put("leaf", "child").put("moved", "parent")
        val current = listOf(CloudFolder("moved", "root", "Moved"))
        assertEquals(setOf("parent", "child", "leaf"),
            pendingFolderRemoval(current, "parent", emptySet(), prior))
        assertEquals(setOf("parent"), pendingFolderRemoval(current, "parent", setOf("child"), prior))
        assertEquals(setOf("parent"), pendingFolderRemoval(emptyList(), "parent", emptySet(), null))
    }

    @Test fun privateRecoveryIsSeparatedByAccountAndProjectWithoutNetworkOrIndex() {
        val root = java.nio.file.Files.createTempDirectory("test-sync").toFile().canonicalFile
        try {
            val recovery = CloudRecovery(root)
            val owner = "user/A"
            val first = recovery.store(owner, "project/one").save("test.dwg") { "AC1027".byteInputStream() }
            val second = recovery.store(owner, "project/two").save("test.dwg") { "AC1027".byteInputStream() }
            val original = first.drawing.file
            assertNotEquals(original, second.drawing.file)
            assertEquals(2, recovery.files(owner).size)
            assertTrue(recovery.files("user/B").isEmpty())
            assertTrue(allowsOriginal(root, original, emptySet(), recovery.accountRoot(owner)))
            assertFalse(allowsOriginal(root, original, emptySet(), recovery.accountRoot("user/B")))
            assertFalse(allowsOriginal(root, original, emptySet()))
            assertEquals(original, recovery.priorStore(owner, original).list().single().file)
            assertThrows(IllegalStateException::class.java) { recovery.priorStore("user/B", original) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun response(url: URL, data: JSONObject) = object : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = data.toString().byteInputStream()
    }
}
