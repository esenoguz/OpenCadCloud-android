package com.opencadcloud.bench

import android.content.Context
import java.net.CookieHandler
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread
import org.json.JSONObject

/** Only fixed categories and bounded totals cross the worker boundary. No durable queue. */
internal object AnonymousDwg {
    private const val endpoint = "https://opencadcloud.com/api/anonymous-dwg/v1"
    private val active = AtomicBoolean()
    // Re-enabling creates a fresh token. Pending batches never regain permission.
    @Volatile private var permit: Any? = null
    val enabled get() = permit != null

    private fun preferences(context: Context) = context.getSharedPreferences("privacy", Context.MODE_PRIVATE)

    fun initialize(context: Context) {
        if (preferences(context).getBoolean("dwg-counts", true)) {
            if (!enabled) permit = Any()
        } else permit = null
    }

    fun setEnabled(context: Context, value: Boolean) {
        permit = if (value) Any() else null
        preferences(context).edit().putBoolean("dwg-counts", value).apply()
    }

    private val versions = setOf("AC1006", "AC1009", "AC1012", "AC1014", "AC1015", "AC1018",
        "AC1021", "AC1024", "AC1027", "AC1032")
    private val types = setOf("LINE", "CIRCLE", "ARC", "POINT", "LWPOLYLINE", "POLYLINE",
        "ELLIPSE", "SPLINE", "INSERT", "MINSERT", "MTEXT", "TEXT", "HATCH", "SOLID",
        "3DFACE", "TRACE", "DIMENSION", "ATTRIB", "ATTDEF")

    fun failed(version: String, reason: String) {
        val token = permit ?: return
        val issue = when (reason) {
            "ACadRust büyük DWG dizinini okuyamadı.", "ACadRust R14 dizinini okuyamadı." -> "index"
            "ACadRust büyük DWG geometrisini hazırlayamadı." -> "geometry"
            "Bu çizimi görüntülemek için yeterli bellek yok." -> "memory"
            "timeout" -> "timeout"
            "decoder" -> "decoder"
            "scene" -> "scene"
            else -> "read"
        }
        submit(token, version, mapOf((issue to "OTHER") to 1))
    }

    fun decoded(version: String, scene: JSONObject) {
        val token = permit ?: return
        val skipped = scene.optJSONObject("skipped")
        val repaired = scene.optInt("repairedBulges")
        if (repaired <= 0 && (skipped == null || skipped.length() == 0)) return
        val counts = linkedMapOf<Pair<String, String>, Int>()
        fun add(issue: String, kind: String, n: Int) {
            if (n <= 0) return
            val key = issue to (kind.takeIf { it in types } ?: "OTHER")
            counts[key] = ((counts[key] ?: 0) + n.coerceAtMost(255)).coerceAtMost(255)
        }
        add("closure", "LWPOLYLINE", repaired)
        skipped?.keys()?.forEach { key ->
            val n = skipped.optInt(key)
            val kind = key.substringAfter('_').substringBefore("_0x")
            when {
                key.startsWith("NONFINITE_") -> add("nonfinite", kind, n)
                key.startsWith("NORMAL_") -> add("normal", kind, n)
                key.startsWith("RECORD_") -> add("record", kind, n)
                key == "invalid_polyline" -> add("invalid", "POLYLINE", n)
                key == "invalid_ellipse" -> add("invalid", "ELLIPSE", n)
                key == "missing_block" -> add("block", "INSERT", n)
                key in types -> add("unsupported", key, n)
            }
        }
        if (counts.isNotEmpty()) submit(token, version, counts)
    }

    private fun submit(token: Any, signature: String, counts: Map<Pair<String, String>, Int>) {
        val dwg = signature.takeIf { it in versions } ?: "UNKNOWN"
        if (!active.compareAndSet(false, true)) return
        runCatching {
            thread(isDaemon = true, name = "dwg-counts") {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    Thread.sleep(2500)
                    if (!request(token, null)) return@thread
                    for ((key, count) in counts.entries.take(6)) {
                        val bytes = JSONObject().put("app", BuildConfig.VERSION_NAME).put("dwg", dwg)
                            .put("kind", key.second).put("issue", key.first).put("count", count)
                            .toString().toByteArray()
                        if (!request(token, bytes)) break
                    }
                } catch (_: Exception) {
                    // Offline or disabled. Never surface a transport error in the viewer.
                } finally {
                    active.set(false)
                }
            }
        }.onFailure { active.set(false) }
    }

    private fun request(token: Any, body: ByteArray?): Boolean {
        if (permit !== token || CookieHandler.getDefault() != null) return false
        val connection = URL(endpoint).openConnection() as HttpsURLConnection
        return try {
            with(connection) {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("User-Agent", "DWG-Counts")
                if (body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(body.size)
                    setRequestProperty("Content-Type", "application/json")
                    if (permit !== token) return false
                    outputStream.use {
                        if (permit !== token) return false
                        it.write(body)
                    }
                }
                permit === token && responseCode == 204 && getHeaderField("X-Occ-Anonymous") == "1"
            }
        } finally {
            connection.disconnect()
        }
    }
}
