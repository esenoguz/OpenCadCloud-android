package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock

/** Inject only the pending request. Compose and the Activity own the dialog and cleanup. */
internal fun Instrumentation.checkPendingDialog() {
    val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    val file = DrawingDownloadScratch.create(targetContext.cacheDir)
    val sidecar = CadTextGlyphs.sidecar(file)
    val retained = DrawingDownloadScratch.create(targetContext.cacheDir)
    val retainedSidecar = CadTextGlyphs.sidecar(retained)
    val monitor = addMonitor(MainActivity::class.java.name, null, false)
    var replacement: android.app.Activity? = null
    try {
        sidecar.writeText("pending")
        retainedSidecar.writeText("retained")
        val uri = Uri.fromFile(file)
        val name = "pending-lab-check.dwg"
        val target = PinTarget(uri.toString(), name, MeasurePoint(0.0, 0.0), emptyMap(), temp = file)
        val incoming = MainActivity::class.java.declaredClasses.single { it.simpleName == "Incoming" }
        val request = incoming.declaredConstructors.single { it.parameterCount == 5 }
            .apply { isAccessible = true }.newInstance(uri, name, false, { error("Unexpected acceptance") }, target::clearTemp)
        val setter = MainActivity::class.java.getDeclaredMethod("setChoice", incoming).apply { isAccessible = true }
        waitForIdleSync()
        val getter = MainActivity::class.java.getDeclaredMethod("getChoice").apply { isAccessible = true }
        val previous = android.view.inspector.WindowInspector.getGlobalWindowViews().toSet()
        runOnMainSync { check(getter.invoke(activity) == null); setter.invoke(activity, request) }
        val deadline = SystemClock.elapsedRealtime() + 6000
        while (true) {
            var visible = false
            runOnMainSync {
                check(getter.invoke(activity) === request) { "Request already cleared" }
                visible = android.view.inspector.WindowInspector.getGlobalWindowViews().any {
                    it !in previous && it.isShown && it.hasWindowFocus() &&
                        (it.layoutParams as? android.view.WindowManager.LayoutParams)?.type ==
                            android.view.WindowManager.LayoutParams.TYPE_APPLICATION
                }
            }
            if (visible) break
            check(SystemClock.elapsedRealtime() < deadline) { "Pending dialog not visible" }
            SystemClock.sleep(100)
        }
        check(file.exists() && sidecar.exists())
        runOnMainSync { activity.recreate() }
        replacement = checkNotNull(waitForMonitorWithTimeout(monitor, 8000))
        waitForIdleSync()
        check(replacement !== activity && activity.isDestroyed)
        check(!file.exists() && !sidecar.exists())
        check(retained.exists() && retainedSidecar.readText() == "retained")
    } finally {
        removeMonitor(monitor)
        runOnMainSync { (replacement ?: activity).finish() }
        listOf(file, sidecar, retained, retainedSidecar).forEach { it.delete() }
    }
}
