package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModerationTest {
    @Test fun projectScopedBlockingAndContentReports() {
        val calls = mutableListOf<JSONObject>()
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                val body = ByteArrayOutputStream()
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = if (url.path == "/api/chat-reports") 201 else 200
                override fun getInputStream(): java.io.InputStream {
                    assertEquals("project", getRequestProperty("X-OpenCadCloud-Project"))
                    if (body.size() > 0) calls.add(JSONObject(body.toString()))
                    return when (url.path) {
                        "/api/directory" -> """{"users":[{"id":"a","name":"A","blockedByMe":true,"chatBlocked":true},{"id":"b","name":"B","chatBlocked":true}]}"""
                        "/api/chat-blocks" -> if (body.size() > 0) """{"ok":true}""" else """{"users":[{"id":"a","name":"A"}]}"""
                        "/api/chat-reports" -> """{"id":"report"}"""
                        else -> error(url.path)
                    }.byteInputStream()
                }
            }
        }
        assertEquals("b", client.moderationUsers("project").single().id)
        assertEquals("a", client.blockedUsers("project").single().id)
        assertTrue(client.photoDirectory("project").isEmpty())
        client.setUserBlocked("project", "b", true)
        client.setUserBlocked("project", "a", false)
        assertTrue(calls[0].getBoolean("blocked"))
        assertFalse(calls[1].getBoolean("blocked"))
        client.reportContent("project", "comment", "event", " spam ", "v", "issue", "record")
        assertEquals(listOf("comment","event","spam","v","issue","record"),
            listOf("kind","target","reason","version","parent","resource").map { calls[2].getString(it) })
        assertTrue(runCatching { client.reportContent("project","user","b"," ") }.isFailure)
        assertEquals(3, calls.size)
    }
}
