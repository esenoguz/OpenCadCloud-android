package com.opencadcloud.bench

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import org.json.JSONArray
import org.json.JSONObject

/** Manual tablet probe of the real Compose detail page. All reads are synthetic. */
class AttachmentReviewActivity : ComponentActivity() {
    val confirmed = CountDownLatch(1)
    private val reads = java.util.concurrent.atomic.AtomicInteger()
    private val client = GatewayClient("https://review.invalid") { url ->
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getInputStream() = when (url.path) {
                "/api/project-options" -> """{"options":{},"attachmentLimitMB":1}"""
                "/api/directory" -> """{"users":[],"roles":[],"companies":[]}"""
                "/api/standalone-issues/issue1" -> {
                    // A late receipt appears after the first confirmation.
                    val added = if (reads.incrementAndGet() == 1) ""
                        else """,{"id":"late","name":"late.pdf","size":42}"""
                    """{"issues":[{"id":"issue1","attachments":[{"id":"old","name":"plan.pdf","size":123}$added]}]}"""
                }
                else -> throw AssertionError("Unexpected route")
            }.byteInputStream()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        AppLanguage.initialize(applicationContext)
        val session = JSONObject().put("base", client.base).put("account", "review")
            .put("expires", System.currentTimeMillis() + 180000)
            .put("cookies", JSONArray()).put("csrf", "fixture")
        client.restoreSession(session.toString(), offline = true)
        val fields = mapOf(
            "Başlık" to "Saha kontrolü", "_project" to "personal",
            "_attachmentUris" to Uri.fromFile(File(cacheDir, "synthetic-review.txt")).toString(),
            "Ekler" to "ölçüler.txt",
        )
        val original = LocalRecord("review", "Issue", fields, owner = "review",
            remote = "issue1", phase = "uncertain")
        val storage = object : RecordStorage {
            var disk = JSONArray().put(original.json()).toString()
            override fun read() = disk
            override fun write(value: String) { disk = value }
            override fun copyAttachments(id: String, fields: Map<String, String>) = fields
        }
        // Stop before sending a new binary. The transfer suite covers actual payloads.
        val outbox = RecordOutbox(storage, networkAllowed = { false })
        setContent {
            LaunchedEffect(outbox) { outbox.load() }
            val rows by outbox.rows.collectAsState()
            val row = rows.singleOrNull() ?: return@setContent
            LaunchedEffect(row) {
                if (row.phase == "pending") {
                    check(row == original.copy(phase = "pending"))
                    check(reads.get() >= 4)
                    confirmed.countDown()
                }
            }
            DrawingWindowTheme(window, true) {
                LocalizedUi {
                    AdaptiveAppLayout {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                                RecordDetails(row, client, outbox, null, null, online = true)
                            }
                        }
                    }
                }
            }
        }
    }
}
