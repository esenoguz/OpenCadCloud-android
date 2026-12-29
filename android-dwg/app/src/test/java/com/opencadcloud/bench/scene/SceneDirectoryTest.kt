package com.opencadcloud.bench

import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SceneDirectoryTest {
    @Test fun digestEncodingMatchesEveryByte() {
        val all = ByteArray(256) { it.toByte() }
        assertEquals(all.joinToString("") { "%02x".format(it) }, all.digestHex())
    }

    @Test fun maximumMetadataRoundTripsWithIndependentCrc() {
        sections
        val large = "x".repeat(1024 * 1024)
        assertTrue(index.commit(large) { true })
        val raw = record.readBytes()
        val crc = CRC32().apply { update(raw, 0, raw.size - 4) }
        assertEquals(crc.value.toInt(), ByteBuffer.wrap(raw).getInt(raw.size - 4))
        assertEquals(large, index.read { true })
    }

    @get:Rule val temp = TemporaryFolder()
    private val key = "a".repeat(64)
    private val root by lazy { temp.newFolder("dwg-v60-stable-faces") }
    private val index by lazy { SceneDirectory(root, key) }
    private val record get() = File(root, "$key.occ")
    private val metadata = """{"version":1,"label":"çizim"}"""
    private val sections by lazy {
        listOf("", ".tiles", ".fill", ".blocks", ".snap", ".images", ".tileindex", ".fillorder")
            .map { File(root, "$key.scene$it").apply { writeBytes(byteArrayOf(1, 2, 3)) } } +
            File(root, "$key.bvh").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    }

    @Test fun cachedFrameRequiresCompleteTypedCoordinatesAndUnits() {
        val fields = mapOf<String, Any>(
            "dwgReader" to "ACadRust", "modelScale" to 0.00001, "insunits" to 0, "segments" to 0L,
            "modelOriginX" to -1234567.25, "modelOriginY" to 0,
        )
        fun valid(values: Map<String, Any>) = SceneCache.validReport(values::get)
        assertTrue(valid(fields))
        assertTrue(valid(fields + ("preview" to false) + ("insunits" to 24)))
        for (key in fields.keys) {
            assertFalse(valid(fields - key))
            for (value in listOf("1", true, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY))
                assertFalse(valid(fields + (key to value)))
        }
        for ((key, value) in listOf(
            "modelScale" to 0, "modelScale" to -1.0, "preview" to true, "preview" to "false",
            "error" to "", "insunits" to -1, "insunits" to 65536, "insunits" to 2.5,
            "segments" to -1, "segments" to 0.5, "segments" to 2147483648L,
        )) assertFalse(valid(fields + (key to value)))
    }

    @Test fun prefetchRequiresMatchingKeyAndValidRecord() {
        val direct = java.util.concurrent.Executor { it.run() }
        fun verified(value: String?) = java.util.concurrent.CompletableFuture.completedFuture(value to 1L)
        var loads = 0
        fun read(value: String): String { loads++; return value }
        assertNull(SceneCache.prefetchVerified(direct, "old", key, verified(metadata), { true }, ::read))
        assertNull(SceneCache.prefetchVerified(direct, key, key, verified(null), { true }, ::read)!!.join())
        assertNull(SceneCache.prefetchVerified(direct, key, key, verified(metadata), { false }, ::read))
        assertEquals(0, loads)
        assertEquals(metadata, SceneCache.prefetchVerified(direct, key, key, verified(metadata), { true }, ::read)!!.join())
        assertEquals(1, loads)
    }

    @Test fun prefetchDiscardsStaleWorkAndAllowsFallback() {
        val direct = java.util.concurrent.Executor { it.run() }
        val record = java.util.concurrent.CompletableFuture.completedFuture<Pair<String?, Long>>(metadata to 1L)
        var active = true
        val stale = SceneCache.prefetchVerified(direct, key, key, record, { active }) {
            active = false
            it
        }
        assertNull(stale!!.join())
        for (failure in listOf(SceneMemoryException(), OutOfMemoryError(), java.io.IOException())) {
            assertNull(SceneCache.prefetchVerified<String, String>(direct, key, key, record, { true }) {
                throw failure
            }!!.join())
        }
        val rejected = java.util.concurrent.Executor { throw java.util.concurrent.RejectedExecutionException() }
        assertNull(SceneCache.prefetchVerified(rejected, key, key, record, { true }) { it })
    }

    @Test fun splitCrcMatchesWholeFileAndRejectsIncompleteReads() {
        val file = sections[1]
        val rng = java.util.Random(42)
        for (size in listOf(0, 1, 2, 31, 65536, 524289, 2000013)) {
            val bytes = ByteArray(size).also(rng::nextBytes)
            file.writeBytes(bytes)
            val sum = CRC32().apply { update(bytes) }.value.toInt()
            assertEquals(sum, index.parallelChecksum(file, size.toLong()) { true })
        }
        val length = file.length()
        val before = index.parallelChecksum(file, length) { true }
        java.io.RandomAccessFile(file, "rw").use { stream ->
            for (offset in listOf(0L, length - 1)) {
                stream.seek(offset)
                val value = stream.read()
                stream.seek(offset)
                stream.write(value xor 1)
                assertNotEquals(before, index.parallelChecksum(file, length) { true })
                stream.seek(offset)
                stream.write(value)
            }
        }
        assertTrue(runCatching { index.parallelChecksum(file, length) { false } }.isFailure)
        assertTrue(runCatching { index.parallelChecksum(file, length + 1) { true } }.isFailure)
        assertTrue(runCatching { index.parallelChecksum(file, length - 1) { true } }.isFailure)
    }

    private fun publish() {
        sections[1].writeBytes(ByteArray(300000) { it.toByte() })
        assertTrue(index.commit(metadata) { true })
        assertEquals(metadata, index.read { true })
    }

    @Test fun failedDecodeRemovesOnlyUncommittedOutput() {
        publish()
        index.discardIncomplete()
        assertEquals(metadata, index.read { true })
        index.invalidate()
        val partial = File(root, "$key.scene.tiles.part").apply { writeText("partial") }
        val raw = File(root, "$key.scene.raw").apply { writeText("raw") }
        val keep = listOf("$key.dwg", "$key.scene.dwg", "$key.scene.other", "b".repeat(64) + ".scene.tiles")
            .map { File(root, it).apply { writeText("keep") } }
        index.discardIncomplete()
        index.discardIncomplete()
        assertTrue((sections + partial + raw).none { it.exists() })
        assertTrue(keep.all { it.readText() == "keep" })
    }

    @Test fun quotaAndDiskFullSurviveNestedExceptions() {
        assertTrue(java.io.IOException("copy", java.io.IOException("write: EDQUOT")).isStorageFull())
        assertTrue(DrawingSpaceException().isStorageFull())
        assertTrue(java.io.IOException("ENOSPC").isStorageFull())
        assertFalse(java.io.IOException("EACCES").isStorageFull())
        assertFalse(java.io.IOException("invalid drawing").isStorageFull())
    }

    @Test fun corruptionAndMissingSectionsAreMisses() {
        publish()
        for (file in sections) {
            val bytes = file.readBytes()
            assertTrue(file.delete())
            assertNull(index.read { true })
            file.writeBytes(bytes.copyOf(bytes.size - 1))
            assertNull(index.read { true })
            bytes[bytes.lastIndex]++
            file.writeBytes(bytes)
            assertNull(index.read { true })
            bytes[bytes.lastIndex]--
            file.writeBytes(bytes)
        }
        assertEquals(metadata, index.read { true })
    }

    @Test fun truncatedWrongVersionAndDamagedRecordsAreMisses() {
        publish()
        val bytes = record.readBytes()
        for (n in bytes.indices) {
            record.writeBytes(bytes.copyOf(n))
            assertNull(index.read { true })
        }
        val damaged = bytes.clone()
        damaged[damaged.size - 6]++
        record.writeBytes(damaged)
        assertNull(index.read { true })
        val buf = ByteBuffer.wrap(bytes)
        buf.putInt(4, 99)
        buf.putInt(bytes.size - 4, CRC32().apply { update(bytes, 0, bytes.size - 4) }.value.toInt())
        record.writeBytes(bytes)
        assertNull(index.read { true })
    }

    @Test fun cancellationNeverPublishesAndZeroLengthSectionsAreValid() {
        sections[4].writeBytes(byteArrayOf())
        publish()
        assertNull(index.read { false })
        index.invalidate()
        assertFalse(index.commit(metadata) { false })
        assertFalse(record.exists())
        assertFalse(root.listFiles()!!.any { it.name.endsWith(".part") })
        assertTrue(index.commit(metadata) { true })
        assertEquals(metadata, index.read { true })
    }

    @Test fun packedTreePreservesSelectionAndRejectsBrokenTopology() {
        val vertices = ByteBuffer.allocate(12 * 2 * 45000).order(java.nio.ByteOrder.nativeOrder())
        repeat(45000) { i ->
            val x = (i % 300).toFloat()
            val y = (i / 300).toFloat()
            vertices.putFloat(x).putFloat(y).putInt(-1)
            vertices.putFloat(x + .8f).putFloat(y).putInt(-1)
        }
        vertices.flip()
        val placements = List(12) { i ->
            val offset = i * 300f
            BlockPlacement(0, floatArrayOf(1f,0f,0f,0f,1f,0f,offset,0f,1f),
                RenderTile(0,0,offset,0f,offset+300f,150f))
        }
        val tiles = listOf(RenderTile(0, 64, 0f, 0f, 32f, 0f))
        val scene = RenderScene(vertices, listOf(tiles), blocks = BlockMeshes(listOf(vertices), placements))
        val original = SegmentSpatialIndex(scene)
        val bytes = java.io.ByteArrayOutputStream()
        assertTrue(original.write(java.io.DataOutputStream(bytes)))
        val packed = bytes.toByteArray()
        val restored = SegmentSpatialIndex(scene, ByteBuffer.wrap(packed))
        repeat(128) { i ->
            val p = MeasurePoint((i * 67 % 3600) + .25, (i % 110).toDouble())
            val a = original.query(p, 1.25)
            val b = restored.query(p, 1.25)
            assertTrue(a.isNotEmpty())
            assertEquals(a.size, b.size)
            for (k in a.indices) assertArrayEquals(a[k], b[k], 0.0)
        }
        val snaps = SnapIndex(ByteBuffer.allocate(0))
        assertTrue(snaps.attach(scene, ByteBuffer.wrap(packed)))
        val bad = ByteBuffer.wrap(packed)
        bad.putInt(packed.size - 4, 0)
        assertFalse(snaps.attach(scene, bad))
        assertNotNull(snaps.nearestGeometry(MeasurePoint(.25, 0.0), .1))
        assertFalse(snaps.attach(scene, ByteBuffer.wrap(packed, 0, 20)))
    }

    @Test fun parallelPointAndSegmentPreparationMatchesSerialBytesAndPicking() {
        val data = ByteBuffer.allocate(12 * 100003).order(java.nio.ByteOrder.nativeOrder())
        repeat(100003) { data.putFloat((it % 500).toFloat()).putFloat((it / 500).toFloat()).putInt(0) }
        val file = File(root, "$key.scene.snap").apply { writeBytes(data.array()) }
        val vertices = ByteBuffer.allocate(24).order(java.nio.ByteOrder.nativeOrder())
        vertices.putFloat(0f).putFloat(0f).putInt(0).putFloat(1f).putFloat(0f).putInt(0).flip()
        val scene = RenderScene(vertices, listOf(listOf(RenderTile(0, 2, 0f, 0f, 1f, 0f))))
        val original = SnapIndex.read(file).also { it.geometry = scene }
        fun bytes(snaps: SnapIndex): ByteArray {
            val result = java.io.ByteArrayOutputStream()
            assertTrue(snaps.writeTree(java.io.DataOutputStream(result)))
            return result.toByteArray()
        }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val built = SnapIndex.buildParallel(file, SceneInput(), scene, executor)
            assertSame(scene, built.geometry)
            assertArrayEquals(bytes(original), bytes(built))
            repeat(200) {
                val p = MeasurePoint(it + .1, it % 100 + .1)
                assertEquals(original.nearest(p, .25), built.nearest(p, .25))
            }
            val point = MeasurePoint(.25, .03)
            assertNotNull(built.nearestGeometry(point, .1))
            assertEquals(original.nearestGeometry(point, .1), built.nearestGeometry(point, .1))
            val unavailable = SceneInput { throw java.io.IOException("unavailable") }
            val failure = runCatching { SnapIndex.buildParallel(file, unavailable, scene, executor) }
            assertTrue(failure.exceptionOrNull() is java.io.IOException)
        } finally {
            executor.shutdown()
        }
    }

    @Test fun crossingBehindMoreThanNinetySixParallelLinesRemainsPickable() {
        val data = ByteBuffer.allocate(24 * 121).order(java.nio.ByteOrder.nativeOrder())
        repeat(120) { line ->
            for (x in listOf(-1f, 1f))
                data.putFloat(x).putFloat(line * .0001f).putInt(-1)
        }
        for (y in listOf(-1f, 1f)) data.putFloat(.025f).putFloat(y).putInt(-1)
        data.flip()
        val tile = RenderTile(0, 242, -1f, -1f, 1f, 1f)
        val index = SnapIndex(ByteBuffer.allocate(0))
        index.geometry = RenderScene(data, listOf(listOf(tile)))
        val hit = checkNotNull(index.pick(MeasurePoint(0.0, 0.0), .05, null,
            SnapOptions(setOf(SnapMode.APPARENT_INTERSECTION)), null))
        assertEquals(11, hit.kind)
        assertEquals(.025, hit.point.x, 1e-7)
        assertEquals(0.0, hit.point.y, 1e-7)
    }

    @Test fun shrinkingSelectionKeepsClosestSegmentsAcrossTilesAndPlacements() {
        val vertices = ByteBuffer.allocate(24 * 256 * 32).order(java.nio.ByteOrder.nativeOrder())
        val tiles = List(256) { tile ->
            repeat(32) { line ->
                val x = (tile * 32 + line) / 8192f
                val flag = when (line % 7) { 0 -> 252; 1 -> 250; else -> 255 }
                for (y in listOf(-1f, 1f)) vertices.putFloat(x).putFloat(y).putInt(flag shl 24)
            }
            RenderTile(tile * 64, 64, tile / 256f, -1f, (tile + 1) / 256f, 1f)
        }
        vertices.flip()
        val mesh = ByteBuffer.allocate(24).order(vertices.order())
        for (x in listOf(-1f, 1f)) mesh.putFloat(x).putFloat(0f).putInt(-1)
        mesh.flip()
        val matrix = floatArrayOf(1f, 0f, 0f, 0f, .0001f, 0f, 0f, .00001f, 1f)
        val placement = BlockPlacement(0, matrix, RenderTile(0, 2, -1f, 0f, 1f, .001f))
        val scene = RenderScene(vertices, listOf(tiles), blocks = BlockMeshes(listOf(mesh), listOf(placement)))
        val index = SegmentSpatialIndex(scene)
        for (model in listOf(false, true)) for (x in listOf(.00123, .27321, .99997)) {
            val p = MeasurePoint(x, 0.0)
            val all = index.query(p, 1.0, 10000, model)
            for (limit in listOf(1, 8, 96)) {
                val hits = index.query(p, 1.0, limit, model)
                assertEquals(limit, hits.size)
                for (i in hits.indices) assertArrayEquals(all[i], hits[i], 0.0)
            }
        }
    }

    @Test fun mappedGridPreservesNearestAndFallsBackForInvalidPermutation() {
        val data = ByteBuffer.allocate(12 * 20000).order(java.nio.ByteOrder.nativeOrder())
        repeat(20000) { data.putFloat((it % 200).toFloat()).putFloat((it / 200).toFloat()).putInt(0) }
        val file = File(root, "$key.scene.snap").apply { writeBytes(data.array()) }
        val original = SnapIndex.read(file)
        val scene = RenderScene(ByteBuffer.allocate(0), listOf(emptyList()))
        original.geometry = scene
        assertTrue(index.writeTree(original))
        val mapped = index.readTree()!!
        val cached = SnapIndex.read(file, mapped)
        assertTrue(cached.gridHit)
        assertTrue(cached.mappedOrder)
        assertTrue(cached.attach(scene, mapped))
        val broken = ByteBuffer.wrap(File(root, "$key.bvh").readBytes())
        val order = 24 + 4 * (128 * 128 + 1)
        broken.putInt(order, broken.getInt(order + 4))
        val fallback = SnapIndex.read(file, broken)
        assertFalse(fallback.gridHit)
        assertFalse(fallback.mappedOrder)
        repeat(200) {
            val p = MeasurePoint(it + .1, it % 100 + .1)
            val hit = original.nearest(p, .25)
            assertNotNull(hit)
            assertEquals(hit, cached.nearest(p, .25))
            assertEquals(hit, fallback.nearest(p, .25))
        }
    }

    @Test fun recentPathIsOnlyAHintAndNeverOverridesAChangedContentKey() {
        val history = temp.newFolder("recent-drawings")
        val folder = File(history, key).apply { mkdir() }
        val recent = File(folder, "test.dwg")
        val size = 4L shl 20
        java.io.RandomAccessFile(recent, "rw").use { it.setLength(size) }
        val hint = SceneCache.candidateKey(history, listOf(recent), size)
        val actual = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(actual, hint)
        assertEquals("hit", SceneCache.verifiedTask(hint, actual, "hit") { error("duplicate work") })
        // Equal length but different source hash, or different font metadata.
        for (changed in listOf("b".repeat(64), key + "font")) {
            val different = java.security.MessageDigest.getInstance("SHA-256")
                .digest(changed.toByteArray()).joinToString("") { "%02x".format(it) }
            assertEquals("fresh", SceneCache.verifiedTask(hint, different, "stale") { "fresh" })
        }
        assertNull(SceneCache.candidateKey(history, listOf(recent), size + 1))
        assertNull(SceneCache.candidateKey(root, listOf(recent), size))
        val older = File(folder, "older.dwg")
        java.io.RandomAccessFile(older, "rw").use { it.setLength(size) }
        assertTrue(older.setLastModified(recent.lastModified() - 60_000))
        val aliases = listOf(older, recent)
        val metadata = CadTextGlyphs.sidecar(recent)
        metadata.createNewFile()
        assertNull(SceneCache.candidateKey(history, aliases, size))
        assertTrue(metadata.delete())
        File(recent.path + ".edited").createNewFile()
        assertNull(SceneCache.candidateKey(history, aliases, size))
    }

    @Test fun recentSnapshotsPreferTheirSourceWithoutCombiningDistinctDocuments() {
        fun item(folder: String, text: String): LocalDrawing {
            val f = File(temp.newFolder(folder), "plan.dwg").apply { writeText(text) }
            return LocalDrawing(f, f.name, f.length())
        }
        val snapshot = item("private", "one")
        val download = item("download", "one")
        val other = item("other", "one")
        val changed = item("changed", "two")
        val paths = mapOf(download.file to "downloads/1", other.file to "cloud/2")
        assertEquals(listOf(download), recentRows(listOf(snapshot, download), paths::get))
        assertEquals(listOf(download, other), recentRows(listOf(download, other), paths::get))
        assertEquals(listOf(download, changed), recentRows(listOf(download, changed), paths::get))
        assertEquals(listOf(download), recentRows(listOf(download, other)) { "same" })
        assertTrue(snapshot.file.exists())
    }

    @Test fun changedRecentFileRequiresTheObservedHash() {
        val history = temp.newFolder("history")
        val folder = File(history, key).apply { mkdir() }
        val target = File(folder, "test.dwg").apply { writeText("old") }
        val oldHash = CadTextGlyphs.sha256(target)
        val input = temp.newFile("input.dwg").apply { writeText("new") }
        val hash = CadTextGlyphs.sha256(input)
        target.writeText("external edit")
        assertTrue(runCatching { MarkupCommit.replaceFile(target, input, oldHash, hash) }.isFailure)
        assertEquals("external edit", target.readText())
        val updated = RecentDrawings(history).rememberVersion("test.dwg", input, hash, listOf(target))
        assertEquals(target, updated.file)
        assertEquals("new", target.readText())
        assertTrue(File(target.path + ".edited").isFile)
    }

    @Test fun diskPreflightKeepsCandidateAndOriginalAndAvoidsFutileEviction() {
        val dir = temp.newFolder("space")
        val input = File(dir, "original.dwg").apply { writeBytes(ByteArray(512)) }
        val active = File(dir, "$key.occ").apply { writeBytes(ByteArray(512)) }
        val stale = File(dir, "e".repeat(64) + ".scene").apply { writeBytes(ByteArray(128)) }
        SceneCache.reclaimForOpen(dir, key, 256) { 0L }
        assertTrue(stale.exists())
        SceneCache.reclaimForOpen(dir, key, 256) { if (stale.exists()) 128L else 256L }
        assertFalse(stale.exists())
        assertTrue(active.exists())
        assertTrue(input.exists())
    }

    @Test fun fullVolumeAndUnknownSizesUseBoundedVolatileWorkspace() {
        val mb = 1024L * 1024
        assertTrue(SceneCache.needsRam(0, 86946179))
        assertTrue(SceneCache.needsRam(0, 0))
        assertTrue(SceneCache.needsRam(511 * mb, 100))
        assertTrue(SceneCache.needsRam(1024 * mb, 86946179))
        assertTrue(SceneCache.needsRam(1024 * mb, Long.MAX_VALUE))
        assertFalse(SceneCache.needsRam(4096 * mb, 86946179))
        assertFalse(SceneCache.needsRam(512 * mb, 1024))
    }
}
