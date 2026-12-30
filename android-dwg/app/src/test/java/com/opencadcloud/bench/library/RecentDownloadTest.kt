package com.opencadcloud.bench

import java.net.HttpURLConnection
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecentDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private val digest = "b".repeat(64)
    private val drawing = CloudDrawing("a".repeat(32), "v2", "test.dwg", 10)

    @Test fun equalContentDoesNotReadBodyOrReplaceFile() {
        val target = temp.newFile("local.dwg").apply { writeText("AC1027test") }
        var requests = 0
        val client = GatewayClient("https://test.invalid") { url ->
            requests++
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode(): Int {
                    assertEquals("W/\"$digest-gzip\", W/\"$digest-identity\"", getRequestProperty("If-None-Match"))
                    return 304
                }
                override fun getHeaderField(name: String) = "W/\"$digest-gzip\""
                override fun getInputStream(): java.io.InputStream = error("No body expected")
            }
        }
        assertNull(client.downloadIfChanged("personal", drawing, target, digest) {})
        assertEquals(1, requests)
        assertEquals("AC1027test", target.readText())
    }

    @Test fun speedUsesCompressedBytesWithoutContentLength() {
        val source = ("AC1027" + "A".repeat(150000)).toByteArray()
        val buffer = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(buffer).use { it.write(source) }
        val compressed = buffer.toByteArray()
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getHeaderFields() = mapOf("Content-Encoding" to listOf("gzip"))
                override fun getInputStream() = compressed.inputStream()
            }
        }
        var received = 0L
        val target = java.io.File(temp.root, "speed.dwg")
        client.download("personal", drawing.copy(size = source.size.toLong()), target,
            onBytes = { received = it }) {}
        assertEquals(compressed.size.toLong(), received)
        assertEquals(source.size.toLong(), target.length())
        assertEquals(2.5, megabytesPerSecond(1250000L, 500000000L), 1e-9)
        assertEquals(0.0, megabytesPerSecond(0L, 500000000L), 0.0)
    }

    @Test fun backStopsTransferAndDiscardsPartialDrawing() {
        val signal = kotlinx.coroutines.Job()
        val target = temp.newFile("kept.dwg").apply { writeText("AC1027original") }
        var reads = 0
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream() = object : java.io.ByteArrayInputStream(ByteArray(200000)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        reads++
                        signal.cancel()
                        return super.read(b, off, len)
                    }
                }
            }
        }
        val failure = runCatching {
            client.download("personal", drawing.copy(size = 200000L), target, transfer = signal) {}
        }.exceptionOrNull()
        assertTrue(failure is java.util.concurrent.CancellationException)
        assertEquals(1, reads)
        assertEquals("AC1027original", target.readText())
        assertFalse(java.io.File(target.path + ".part").exists())
    }

    @Test fun partialDownloadKeepsLocalBytesAndRemovesStagingFile() {
        val target = temp.newFile("local.dwg").apply { writeText("AC1027test") }
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream() = "AC1027".byteInputStream()
            }
        }
        assertTrue(runCatching { client.downloadIfChanged("personal", drawing, target, digest) {} }.isFailure)
        assertEquals("AC1027test", target.readText())
        assertFalse(java.io.File(target.path + ".part").exists())
    }
}
