package com.opencadcloud.bench

import java.net.HttpURLConnection
import org.junit.Assert.*
import org.junit.Test

class MarkupTransferTest {
    private val target = DraftBinding("file:///drawing.dwg", "b".repeat(64), "100:200:10")
    private val row = MarkupEntry("AB", "Ölçü\nkontrol", listOf(105.0, 196.0, 6.0, 8.0), color = 30)

    @Test fun usesTargetFrameAndKeepsTextAndColor() {
        val imported = transferMarkups(listOf(row), emptyList(), target).single()
        assertEquals(MeasurePoint(.5, -.4), imported.start)
        assertEquals(MeasurePoint(1.1, .4), imported.end)
        assertEquals(row.note, imported.note)
        assertEquals(30, imported.color)
    }

    @Test fun duplicatesIgnoreHandlesButRespectPositionAndText() {
        val other = row.copy(handle = "AC")
        val moved = row.copy(rect = listOf(150.0, 196.0, 6.0, 8.0))
        val result = transferMarkups(listOf(row, other, moved, moved, row.copy(note = "new")), listOf(row), target)
        assertEquals(2, result.size)
        assertEquals(5.0, result.first().start.x, 1e-9)
        assertEquals("new", result.last().note)
        assertTrue(transferMarkups(listOf(other), listOf(row), target).isEmpty())
    }

    @Test fun invalidBatchesAreRejectedAsAWhole() {
        for (invalid in listOf(row.copy(note = "x".repeat(2049)), row.copy(color = -1),
                row.copy(rect = listOf(Double.NaN, 2.0, 3.0, 4.0)))) {
            assertTrue(runCatching { transferMarkups(listOf(row, invalid), emptyList(), target) }.isFailure)
        }
        assertTrue(runCatching { transferMarkups(List(257) { row.copy(note = "note $it") }, emptyList(), target) }.isFailure)
    }

    @Test fun linkedVersionLookupUsesFileIdAndActualFolder() {
        val file = "a".repeat(32)
        val client = GatewayClient("https://example.invalid") { url ->
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    assertEquals("personal", getRequestProperty("X-OpenCadCloud-Project"))
                    return when (url.file) {
                        "/api/file-sync/$file" -> """{"folder":"sub"}"""
                        "/api/files?folder=sub" -> """{"files":[
                            {"id":"other","name":"drawing.dwg","versions":[]},
                            {"id":"$file","name":"renamed.dwg","versions":[
                                {"id":"v1","size":555,"number":1},{"id":"v2","size":666,"number":2}]}]}"""
                        else -> error(url.file)
                    }.byteInputStream()
                }
            }
        }
        val versions = client.markupVersions("personal", file, "drawing.dwg")
        assertEquals(listOf("v2", "v1"), versions.map { it.version })
        assertTrue(versions.all { it.id == file })
    }
}
