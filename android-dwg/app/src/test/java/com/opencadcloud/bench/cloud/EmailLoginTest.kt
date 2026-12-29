package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EmailLoginTest {
    private val challenge = "b".repeat(64)
    private val requests = mutableListOf<String>()
    private val sent = ByteArrayOutputStream()

    private fun client(loginStatus: Int, response: String) =
        GatewayClient("https://example.invalid") { url ->
            requests.add(url.path)
            val body = when (url.path) {
                "/auth" -> """<meta name="csrf-token" content="sample">"""
                "/api/auth/login" -> response
                "/api/me" -> """{"user":{"id":"local","name":"Sample"}}"""
                else -> error("Unexpected route")
            }
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = if (url.path == "/api/auth/login") loginStatus else 200
                override fun getInputStream() = body.byteInputStream()
                override fun getOutputStream() = sent
                override fun getHeaderFields(): Map<String, List<String>> = emptyMap()
            }
        }

    @Test fun pendingLoginNeverLoadsProfileOrCreatesAnAccount() {
        val pending = client(202, """{"factorRequired":true,"challenge":"$challenge"}""")
        val step = assertThrows(EmailCodeRequired::class.java) {
            pending.login("sample", "fixture")
        }
        assertEquals(challenge, step.challenge)
        assertEquals(listOf("/auth", "/api/auth/login"), requests)
        assertEquals("", pending.accountId)
        assertFalse(JSONObject(sent.toString()).has("code"))
    }

    @Test fun confirmationPreservesLeadingZerosAndKeepsSecretsOutOfSnapshot() {
        val gateway = client(200, """{"ok":true}""")
        assertEquals("Sample", gateway.login("sample", "fixture", challenge, "001234"))
        val payload = JSONObject(sent.toString())
        assertEquals("001234", payload.getString("code"))
        assertEquals(challenge, payload.getString("challenge"))
        assertEquals("local", gateway.accountId)
        val saved = gateway.sessionSnapshot()
        for (secret in listOf("fixture", "001234", challenge)) assertFalse(saved.contains(secret))
    }

    @Test fun ordinarySignInStillWorksWithoutChallengeFields() {
        assertEquals("Sample", client(200, """{"ok":true}""").login("sample", "fixture"))
        assertFalse(JSONObject(sent.toString()).has("challenge"))
    }

    @Test fun pendingStatusCannotCompleteEvenIfBodyClaimsSuccess() {
        val gateway = client(202, """{"ok":true}""")
        assertThrows(GatewayFailure::class.java) { gateway.login("sample", "fixture") }
        assertFalse(requests.contains("/api/me"))
    }

    @Test fun incompleteChallengeStopsBeforeProfile() {
        val gateway = client(202, """{"factorRequired":true}""")
        assertThrows(GatewayFailure::class.java) { gateway.login("sample", "fixture") }
        assertFalse(requests.contains("/api/me"))
    }
}
