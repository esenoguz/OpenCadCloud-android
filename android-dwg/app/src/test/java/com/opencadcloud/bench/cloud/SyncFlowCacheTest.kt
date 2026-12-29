package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class SyncFlowCacheTest {
    @Test fun uploadTimeUsesServerVersionEvenAfterRetry() {
        val json = org.json.JSONObject().put("id", "version").put("number", 3)
            .put("created", "2026-12-16T05:10:34.123456+00:00")
        val version = SyncVersion.fromServer(json)!!
        assertEquals(java.time.Instant.parse("2026-12-16T05:10:34.123Z").toEpochMilli(), version.created)
        assertEquals(3, version.number)
        assertNull(SyncVersion.fromServer(json.put("created", "invalid")))
        val cache = SyncFlowCache()
        val row = SyncFlowRecord("id", "a.dwg", "synced", "", 42, 120, "op", version)
        fun snapshot(active: Set<String>) =
            cache.snapshot(1L, "owner", active, emptyMap()) { listOf(row) }.single()
        val entry = snapshot(emptySet())
        assertTrue(entry.synced)
        assertEquals(version, entry.version)
        assertFalse(entry.copy(error = "failed").synced)
        assertFalse(snapshot(setOf("id")).synced)
        assertTrue(snapshot(emptySet()).synced)
    }

    @Test fun explicitUploadCanUseCellularWithoutChangingAutomaticPolicy() {
        assertFalse(SyncNetworkPolicy.permits(wifiOnly = true, connected = true, wifi = false))
        assertTrue(SyncNetworkPolicy.permits(true, true, false, manual = true))
        assertFalse(SyncNetworkPolicy.permits(true, false, false, manual = true))
        assertFalse(SyncNetworkPolicy.permits(true, true, false))
    }

    @Test fun largeIndexDoesNotRepeatParsingOnIdleTicks() {
        for (size in listOf(100, 10_000)) {
            val json = org.json.JSONArray()
            repeat(size) { i ->
                json.put(org.json.JSONObject().put("id", i.toString()).put("name", "item-$i")
                    .put("state", "pending").put("updated", i).put("bytes", 1024L))
            }
            val text = json.toString()
            var reads = 0
            fun parse(): List<SyncFlowRecord> {
                reads++
                val rows = org.json.JSONArray(text)
                return (0 until rows.length()).map { i ->
                    val row = rows.getJSONObject(i)
                    SyncFlowRecord(row.getString("id"), row.getString("name"), row.getString("state"),
                        "", row.getLong("updated"), row.getLong("bytes"), "op-$i")
                }.sortedByDescending { it.updated }
            }
            val cache = SyncFlowCache()
            val first = cache.snapshot(1, "u", emptySet(), emptyMap(), ::parse)
            val warm = kotlin.system.measureNanoTime {
                repeat(100) {
                    assertSame(first, cache.snapshot(1, "u", emptySet(), emptyMap(), ::parse))
                }
            }
            assertEquals(1, reads)
            val cold = kotlin.system.measureNanoTime {
                repeat(5) { cache.snapshot(it.toLong() + 2, "u", emptySet(), emptyMap(), ::parse) }
            }
            assertEquals(6, reads)
            assertEquals(size, first.size)
            println("rows=" + size + " refreshedNs=" + cold / 5 + " reusedNs=" + warm / 100)
        }
    }

    @Test fun snapshotIsAccountBoundAndProgressDoesNotReadDisk() {
        val cache = SyncFlowCache()
        var reads = 0
        fun load(account: String?, revision: Long = 0, percent: Int? = null) =
            cache.snapshot(revision, account,
                if (percent != null) setOf("id") else emptySet(),
                if (percent != null) mapOf("op" to percent) else emptyMap()) {
                reads++
                listOf(SyncFlowRecord("id", account!!, "pending", "", 0, 1, "op"))
            }
        val first = load("alice")
        assertSame(first, load("alice"))
        assertEquals(42, load("alice", percent = 42).single().percent)
        assertEquals("uploading", load("alice", percent = 60).single().state)
        assertEquals("pending", load("alice").single().state)
        assertEquals(1, reads)
        assertEquals("bob", load("bob").single().name)
        assertTrue(load(null).isEmpty())
        load("alice")
        load("alice", 1)
        assertEquals(4, reads)
    }
}
