package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionRejectionTest {
    private var revision: String? = "original"
    private val store = SessionRevisions({ revision }) { revision = it }
    private var calls = 0
    private var removals = 0

    private fun snapshot(lifetime: Long = 600000) = JSONObject()
        .put("base", "https://example.invalid")
        .put("expires", System.currentTimeMillis() + lifetime)
        .put("csrf", "test")
        .put("cookies", org.json.JSONArray())
        .put("account", "fixture")
        .put("displayName", "Sample")
        .toString()

    private fun gateway(status: Int): GatewayClient {
        val client = GatewayClient("https://example.invalid") { url ->
            calls++
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getHeaderFields(): Map<String, List<String>> = emptyMap()
                override fun getResponseCode() = status
                override fun getInputStream() = """{"user":null}""".byteInputStream()
                override fun getOutputStream() = ByteArrayOutputStream()
            }
        }
        client.onSessionRejected {
            if (store.replaceIfCurrent("original", null)) removals++
        }
        return client
    }

    @Test fun rejectedWorkspaceStopsParentAndClearsOnlyOnce() {
        val client = gateway(401)
        client.restoreSession(snapshot(), offline = true)
        assertThrows(GatewayFailure::class.java) { client.folders("a".repeat(32) + ":main") }
        assertNull(revision)
        assertThrows(GatewayFailure::class.java) { client.projects() }
        assertEquals(1, calls)
        assertEquals(1, removals)
    }

    @Test fun lateRejectionPreservesNewLogin() {
        val client = gateway(401)
        client.restoreSession(snapshot(), offline = true)
        store.replace("next")
        assertThrows(GatewayFailure::class.java) { client.projects() }
        assertEquals("next", revision)
        assertEquals(0, removals)
    }

    @Test fun forbiddenAndServiceFailureKeepOfflineOwnership() {
        for (status in listOf(403, 503)) {
            val client = gateway(status)
            client.restoreSession(snapshot(), offline = true)
            assertEquals(status, assertThrows(GatewayFailure::class.java) { client.projects() }.status)
            assertEquals("original", revision)
        }
    }

    @Test fun missingProfileRetiresRestoredSession() {
        assertThrows(GatewayFailure::class.java) { gateway(200).restoreSession(snapshot()) }
        assertNull(revision)
    }

    @Test fun expiredOfflineSessionIsRetiredWithoutNetwork() {
        assertThrows(GatewayFailure::class.java) {
            gateway(200).restoreSession(snapshot(-1000), offline = true)
        }
        assertNull(revision)
        assertEquals(0, calls)
    }
}
