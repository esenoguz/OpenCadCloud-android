package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DrawingSession
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Hosts the real selection dialog without starting MainActivity or restoring user state. */
class PendingAcceptanceActivity : ComponentActivity() {
    internal val choice = CompletableFuture<Boolean?>()
    private var pending by mutableStateOf(true)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        check(packageName == "com.opencadcloud.acadrust.lab")
        setContent {
            MaterialTheme {
                if (pending) DocumentChoice("synthetic-current.dwg", "synthetic-incoming.dwg") { keep ->
                    check(choice.complete(keep)) { "Dialog submitted more than once" }
                    pending = false
                }
            }
        }
    }
}

private fun SemanticsNode.openInTabAction(label: String, ancestorAction: (() -> Boolean)? = null): (() -> Boolean)? {
    if (config.contains(SemanticsProperties.Disabled) || boundsInWindow.isEmpty) return null
    // The unmerged tree can put the label and click action on separate nodes.
    val action = config.getOrNull(SemanticsActions.OnClick)?.action ?: ancestorAction
    if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return action
    return children.firstNotNullOfOrNull { it.openInTabAction(label, action) }
}

internal fun Instrumentation.checkPendingAcceptance() {
    val context = targetContext
    check(context.packageName == "com.opencadcloud.acadrust.lab")
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "pending-acceptance-").toFile()
    val preferences = "${root.name}-drawing-origins"
    val testContext = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "drawing-origins") { "Unexpected storage in acceptance check: $name" }
            return super.getSharedPreferences(preferences, mode)
        }
    }
    var page: PendingAcceptanceActivity? = null
    try {
        val currentFile = File(root, "synthetic-current.dwg").apply { writeBytes(CadFixtures.blank()) }
        val sentinel = CadTextGlyphs.sidecar(currentFile).apply { writeText("synthetic sentinel") }
        val currentHash = CadTextGlyphs.sha256(currentFile)
        val sentinelHash = CadTextGlyphs.sha256(sentinel)
        val incoming = DrawingDownloadScratch.create(testContext.cacheDir).apply { writeBytes(CadFixtures.sample()) }
        val incomingHash = CadTextGlyphs.sha256(incoming)
        val incomingSidecar = CadTextGlyphs.sidecar(incoming).apply {
            writeText(JSONObject().put("sourceSha256", incomingHash).put("display", JSONObject()).toString())
        }
        val incomingSidecarHash = CadTextGlyphs.sha256(incomingSidecar)
        check(incomingHash != currentHash)

        val activity = startActivitySync(Intent(context, PendingAcceptanceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PendingAcceptanceActivity
        page = activity
        val deadline = SystemClock.elapsedRealtime() + 6000
        while (!activity.choice.isDone) {
            runOnMainSync {
                val button = WindowInspector.getGlobalWindowViews().asSequence()
                    .mapNotNull { it.panelRoot() }
                    .filter { root ->
                        val view = root as? View
                        view != null && view.isAttachedToWindow && view.isShown &&
                            view.windowVisibility == View.VISIBLE && view.findViewTreeLifecycleOwner() === activity
                    }
                    .firstNotNullOfOrNull { root ->
                        root.semanticsOwner.unmergedRootSemanticsNode.openInTabAction(ui("Sekmede aç"))
                    }
                if (button != null) check(button()) { "Open-in-tab action was rejected" }
            }
            if (activity.choice.isDone) break
            check(SystemClock.elapsedRealtime() < deadline) { "Open-in-tab button was not visible" }
            SystemClock.sleep(50)
        }
        check(activity.choice.get(1, TimeUnit.SECONDS) == true) { "The dialog did not accept a new tab" }

        val recentFolder = File(root, "recent-drawings")
        val opener = DrawingOpenCoordinator(testContext, RecentDrawings(recentFolder), LocalDrawings(File(root, "drawings")))
        val uri = Uri.fromFile(incoming)
        val name = "synthetic-incoming.dwg"
        val source = opener.describe(uri, name, ramRetry = false)
        val staging = File(root, "staged.dwg")
        val staged = opener.stage(uri, null, staging, source.sizeHint, null, null) { true }
        check(staged.hash == incomingHash && staged.bytes == incoming.length())
        val (retained, target) = opener.rememberSource(uri, source, staging, staged)
        check(retained.canonicalFile.toPath().startsWith(recentFolder.canonicalFile.toPath()))
        check(target == Uri.fromFile(retained))

        val previous = DocumentTab("current", Uri.fromFile(currentFile).toString(), currentFile.name)
        val next = DocumentTab("incoming", target.toString(), name)
        val session = DrawingSession().presented(previous, quiet = false)
            .opening(existing = null, replace = null, displayedKey = previous.key)
            .presented(next, quiet = false)
        check(!session.openingTab && session.tabs.items.size == 2 && session.tabs.items.first() == previous)
        val selected = checkNotNull(session.tabs.current)
        check(selected.key == next.key && selected.source == next.source && selected.name == next.name)

        PinTarget(uri.toString(), name, MeasurePoint(0.0, 0.0), emptyMap(), temp = incoming).clearTemp()
        check(!incoming.exists() && !incomingSidecar.exists())
        check(CadTextGlyphs.sha256(retained) == incomingHash)
        check(CadTextGlyphs.sha256(CadTextGlyphs.sidecar(retained)) == incomingSidecarHash)
        check(CadTextGlyphs.sha256(currentFile) == currentHash && CadTextGlyphs.sha256(sentinel) == sentinelHash)
    } finally {
        page?.let { runOnMainSync { it.finish() } }
        context.deleteSharedPreferences(preferences)
        check(root.deleteRecursively()) { "Could not remove the synthetic acceptance fixture" }
    }
}
