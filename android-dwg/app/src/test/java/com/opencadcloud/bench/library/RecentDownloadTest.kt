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
