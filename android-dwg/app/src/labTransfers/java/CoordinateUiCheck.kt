package com.opencadcloud.bench

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.core.app.ActivityOptionsCompat
import com.opencadcloud.acadrust.CadEngine
import java.util.concurrent.FutureTask

internal fun panelRegistry() = object : ActivityResultRegistryOwner {
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
            input: I, options: ActivityOptionsCompat?) = error("External launch forbidden")
    }
}

/** Real panel and writer on the private drawing display. No picker or account access. */
internal fun Instrumentation.checkCoordinateUi(
    drawing: DrawingView, data: ByteArray, source: DraftBinding, report: Bundle,
) {
    val registry = panelRegistry()
    fun <T> main(block: () -> T): T = FutureTask<T> { block() }.let { runOnMainSync(it); it.get() }
    val rows = listOf(MeasurePoint(.1, .2), MeasurePoint(.2, .3, 0.0), MeasurePoint(.3, .4, -12.5))
    var showZ by mutableStateOf(false)
    var placing by mutableStateOf(false)
    var viewerBack = false
    var saved: CoordinateTable? = null
    var fitRequest: CoordinateTable? = null
    val displayId = main {
        val pose = drawing.transform
        // Leave room for 50 text units. XY takes 46, XYZ needs 66.
        val h = pose.model(10f, 0f).x - pose.model(0f, 0f).x
        val placement = TablePlacement(pose.model(pose.width - 500f, 120f), h)
        val overlay = ComposeView(drawing.context)
        overlay.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                MaterialTheme {
                    AdaptiveAppLayout {
                        Box(Modifier.fillMaxSize()) {
                            androidx.activity.compose.BackHandler { viewerBack = true }
                            CoordinatePanel(source, source.frame, rows, drawing, placing, false, showZ,
                                placement, {}, { fitRequest = it }, null, {}, {}, {}, {}, {}, { placing = it }, { _, _ -> }, {}, {},
                                { table, _ -> check(saved == null); saved = table }, {})
                        }
                    }
                }
            }
        }
        drawing.addView(overlay, ViewGroup.LayoutParams(-1, -1))
        drawing.display.displayId.also { check(it != 0) }
    }
    fun tap(label: String) {
        val deadline = SystemClock.uptimeMillis() + 4000
        fun button(n: SemanticsNode): SemanticsNode? {
            if (n.config.contains(SemanticsActions.OnClick) &&
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return n
            return n.children.firstNotNullOfOrNull(::button)
        }
        do {
            SystemClock.sleep(90)
            val sent = main {
                val root = drawing.rootView
                check(root.display.displayId == displayId &&
                    root.context.packageName == "com.opencadcloud.acadrust.lab")
                val node = root.panelRoot()?.semanticsOwner?.rootSemanticsNode?.let(::button) ?: return@main false
                if (node.config.contains(SemanticsProperties.Disabled)) return@main false
                val p = node.boundsInWindow.center
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, p.x, p.y, 0)
                    try { check(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                true
            }
            if (sent) return
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing coordinate control $label")
    }
    fun preview(columns: String, expanded: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 4000
        fun matches(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(ui("Tablo") + " · " + columns) == true ||
                node.children.any(::matches)
        while (!main {
            drawing.panelRoot()?.semanticsOwner?.rootSemanticsNode?.let(::matches) == true &&
                (if (expanded) fitRequest?.hasZ == true else fitRequest == null)
        }) {
            check(SystemClock.uptimeMillis() < deadline) { "Preview or fit mismatch for $columns" }
            SystemClock.sleep(50)
        }
    }
    tap(ui("Kaydet"))
    preview("No, X, Y", false)
    tap(ui("Geri"))
    main { check(!placing && !viewerBack && saved == null) }
    tap(ui("Kaydet"))
    preview("No, X, Y", false)
    // The viewer owns system Back even with a preview visible.
    val dispatcher = main { checkNotNull(drawing.findViewTreeOnBackPressedDispatcherOwner()).onBackPressedDispatcher }
    val deadline = SystemClock.uptimeMillis() + 4000
    while (!main { dispatcher.hasEnabledCallbacks() }) {
        check(SystemClock.uptimeMillis() < deadline) { "Missing viewer Back callback" }
        SystemClock.sleep(40)
    }
    main { dispatcher.onBackPressed() }
    main {
        check(viewerBack && placing && saved == null)
        placing = false
        showZ = true
    }
    waitForIdleSync()
    tap(ui("Kaydet"))
    preview("No, X, Y, Z", true)
    tap(ui("DWG’ye yaz"))
    val result = main { checkNotNull(saved) }
    check(result.hasZ && result.rows == rows)
    val packet = checkNotNull(encodePlanTable(result.payload(source), 7, 0, false))
    val bytes = CadEngine.table(data, packet)
    val revised = source.copy(revision = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).digestHex())
    val table = coordinateCatalog(CadEngine.catalog(bytes, 7).decodeToString(), revised).single()
    check(table.hasZ && table.rows.map { it.z } == rows.map { it.z })
    report.putString("coordinateUi", "Direct XY preview, Back, direct XYZ preview and DWG reopen with missing, zero and negative Z")
}
