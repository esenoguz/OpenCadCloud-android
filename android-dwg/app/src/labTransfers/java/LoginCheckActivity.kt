package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONObject

/** Exercise the real login form with in-memory responses and no session store. */
class LoginCheckActivity : ComponentActivity() {
    @Volatile var pending = 0
    @Volatile var rejected = false
    @Volatile var confirmed = false
    @Volatile var complete = false

    private fun fixtureClient() = GatewayClient("https://example.invalid") { url ->
        object : HttpURLConnection(url) {
            val sent = ByteArrayOutputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode(): Int {
                if (url.path != "/api/auth/login") return 200
                val body = JSONObject(sent.toString())
                if (!body.has("code")) return 202
                if (body.getString("code") == "123456") {
                    rejected = true
                    return 403
                }
                return 200
            }
            override fun getErrorStream() = """{"error":"Invalid fixture code"}""".byteInputStream()
            override fun getHeaderFields(): Map<String, List<String>> = emptyMap()
            override fun getOutputStream() = sent
            override fun getInputStream() = when (url.path) {
                "/auth" -> """<meta name="csrf-token" content="sample">"""
                "/api/auth/login" -> {
                    val body = JSONObject(sent.toString())
                    check(body.getString("username") == "sample" && body.getString("password") == "fixture")
                    if (!body.has("code")) {
                        pending++
                        val id = pending.toString().repeat(64)
                        """{"factorRequired":true,"challenge":"$id"}"""
                    } else {
                        check(pending == 2 && body.getString("challenge") == "2".repeat(64))
                        check(body.getString("code") == "001234")
                        confirmed = true
                        """{"ok":true}"""
                    }
                }
                "/api/auth/logout" -> """{"ok":true}"""
                "/api/me" -> {
                    check(confirmed)
                    """{"user":{"id":"local","name":"Sample"}}"""
                }
                "/api/library-spaces" -> {
                    check(confirmed)
                    """{"projects":[{"id":"demo","name":"Trial"}]}"""
                }
                else -> error("Unexpected fixture route")
            }.byteInputStream()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLanguage.initialize(applicationContext)
        setContent {
            val scope = rememberCoroutineScope()
            val state = remember { GatewayState(scope, cacheDir, authClient = { fixtureClient() }) }
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(48.dp)) {
                    GatewayLogin(state) {
                        check(state.user == "Sample" && state.client?.accountId == "local")
                        check(state.projects.single().name == "Trial")
                        complete = true
                    }
                }
            }
        }
    }
}

internal fun Instrumentation.checkLoginForm() {
    val intent = Intent(targetContext, LoginCheckActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val page = startActivitySync(intent) as LoginCheckActivity
    try {
        val automation = uiAutomation
        fun nodes(): List<AccessibilityNodeInfo> {
            var active = false
            runOnMainSync { active = page.hasWindowFocus() && !page.isFinishing && !page.isDestroyed }
            if (!active) return emptyList()
            val root = automation.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != targetContext.packageName) return emptyList()
            val all = mutableListOf<AccessibilityNodeInfo>()
            fun visit(node: AccessibilityNodeInfo) {
                all.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it) }
            }
            visit(root)
            return all
        }
        fun await(label: String, condition: (List<AccessibilityNodeInfo>) -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 8000
            while (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(120)
                val items = nodes()
                if (items.isNotEmpty() && condition(items)) return
            }
            error("Login check timed out at $label")
        }
        fun fill(index: Int, text: String) {
            val field = nodes().filter { it.isEditable }[index]
            val data = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, data))
            waitForIdleSync()
        }
        fun button(items: List<AccessibilityNodeInfo>, key: String): AccessibilityNodeInfo? {
            var node = items.firstOrNull { it.text?.toString() == ui(key) }
            while (node != null && !node.isClickable) node = node.parent
            return node
        }
        fun click(key: String) {
            await("button $key") { button(it, key)?.isEnabled == true }
            check(button(nodes(), key)!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        val submit = "Giriş yap"
        await("credentials") { it.count { n -> n.isEditable } == 2 }
        fill(0, "sample")
        repeat(2) { round ->
            fill(1, "fixture")
            click(submit)
            await("code") { items ->
                items.count { it.isEditable } == 1 && button(items, "Vazgeç")?.isEnabled == true
            }
            check(page.pending == round + 1 && !page.confirmed && !page.complete)
            fill(0, "00123")
            check(button(nodes(), submit)?.isEnabled == false)
            if (round == 0) {
                click("Vazgeç")
                await("cancel") { items ->
                    items.count { it.isEditable } == 2 && button(items, submit)?.isEnabled == false
                }
            }
        }
        fill(0, "123456")
        click(submit)
        await("retry") { items ->
            page.rejected && button(items, "Vazgeç")?.isEnabled == true &&
                button(items, submit)?.isEnabled == false
        }
        check(!page.confirmed && !page.complete)
        fill(0, "001234")
        click(submit)
        await("session") { page.complete && page.confirmed }
    } finally {
        runOnMainSync { page.finish() }
    }
}
