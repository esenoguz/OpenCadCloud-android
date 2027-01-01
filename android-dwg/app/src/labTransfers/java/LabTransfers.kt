package com.opencadcloud.bench

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/** Only synthetic transfer checks. No device network changes or live account options. */
class LabTransfers : Instrumentation() {
    private var sceneCheck: String? = null
    private var sessionStorageOnly = false
    private var accountOnly = false
    private var login = false
    private var gesture = false
    private var review = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        sceneCheck = arguments?.getString("sceneCheck")
        sessionStorageOnly = arguments?.getString("sessionStorageOnly") == "true"
        accountOnly = arguments?.getString("accountOnly") == "true"
        login = arguments?.getString("login") == "true"
        gesture = arguments?.getString("gesture") == "true"
        review = arguments?.getString("review") == "true"
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            check(targetContext.packageName == "com.opencadcloud.acadrust.lab")
            if (sceneCheck == "glyph-path") {
                val probe = java.io.File.createTempFile("glyph-check-", ".dwg", targetContext.cacheDir)
                try {
                    NativeText.initialize(targetContext.assets, probe, org.json.JSONObject())
                    val edges = NativeText.outline("Ö8Ç", 0.0, "fixture", 10.0)
                    check(edges.size > 4 && (edges.size - 4) % 6 == 0 && edges.all { it.isFinite() })
                    check(edges[2] > edges[0] && edges[3] > edges[1])
                    val path = android.graphics.Path()
                    for (i in 4 until edges.size step 6) {
                        path.moveTo(edges[i], edges[i + 1])
                        path.lineTo(edges[i + 2], edges[i + 3])
                    }
                    val bitmap = android.graphics.Bitmap.createBitmap(256, 128, android.graphics.Bitmap.Config.ARGB_8888)
                    try {
                        val matrix = android.graphics.Matrix()
                        matrix.setRectToRect(android.graphics.RectF(edges[0], edges[1], edges[2], edges[3]),
                            android.graphics.RectF(4f, 4f, 252f, 124f), android.graphics.Matrix.ScaleToFit.CENTER)
                        path.transform(matrix)
                        android.graphics.Canvas(bitmap).drawPath(path, android.graphics.Paint().apply {
                            style = android.graphics.Paint.Style.STROKE
                            strokeWidth = 2f
                        })
                        val pixels = IntArray(256 * 128)
                        bitmap.getPixels(pixels, 0, 256, 0, 0, 256, 128)
                        check(pixels.count { it != 0 } > 100)
                        report.putInt("glyphEdges", (edges.size - 4) / 6)
                    } finally {
                        bitmap.recycle()
                    }
                } finally {
                    probe.delete()
                }
                report.putString("glyphPath", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "pending-dialog") {
                checkPendingDialog()
                report.putString("pendingDialog", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "pending-acceptance") {
                checkPendingAcceptance()
                report.putString("pendingAcceptance", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "pending-drawing") {
                runOnMainSync { checkPendingDrawing(targetContext.cacheDir) }
                report.putString("pendingDrawing", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "download-scratch") {
                checkDownloadScratch(targetContext.cacheDir)
                report.putString("downloadScratch", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "diagnostic-phase") {
                for (value in listOf("decode", "geometry", "cache")) check(diagnosticPhase(value) == value)
                for (value in listOf("", "source.dwg", "decode\r\ncache", "cache\u2028extra", "a\tb")) {
                    check(diagnosticPhase(value) == "unknown")
                }
                report.putString("diagnosticPhase", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sessionStorageOnly) {
                report.putString("sessionProvider", checkSessionStorage(targetContext))
                report.putString("sessionStorage", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "tool-panels" || sceneCheck == "rtl-ui" || sceneCheck == "path-ui" || sceneCheck == "tab-ui" || sceneCheck == "layer-ui" || sceneCheck == "draft-ui") {
                checkTabUi(report, sceneCheck == "layer-ui", sceneCheck == "draft-ui", sceneCheck == "path-ui", sceneCheck == "rtl-ui", sceneCheck == "tool-panels")
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "photo-import") {
                checkPhotoRecovery(targetContext, signedIn = false, importOnly = true)
                checkPhotoRecovery(targetContext, signedIn = true, importOnly = true)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "legacy-groups") {
                checkLegacyGroups(targetContext.cacheDir, report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "legacy-markup") {
                checkLegacyMarkup(targetContext.cacheDir, report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            val legacyVersion = when (sceneCheck) {
                "r2000-line" -> "AC1015"
                "r2004-line" -> "AC1018"
                "r2007-line" -> "AC1021"
                else -> null
            }
            if (legacyVersion != null) {
                val engine = com.opencadcloud.acadrust.CadEngine
                val source = java.io.File(targetContext.cacheDir, "$sceneCheck.dwg")
                check(source.length() in 21L..DecoderMemory.SMALL_EXTERNAL_BYTES)
                val input = source.readBytes()
                check(input.take(6).toByteArray().decodeToString() == legacyVersion)
                val first = checkNotNull(engine.externalLine(input, doubleArrayOf(0.0,0.0,3.0,4.0), 1))
                checkNotNull(engine.importPlan(first))
                val second = checkNotNull(engine.externalLine(first, doubleArrayOf(1.0,2.0,3.0,4.0), 2))
                checkNotNull(engine.importPlan(second))
                check(second.take(6).toByteArray().decodeToString() == legacyVersion)
                fun catalog(data: ByteArray) = readDraftCatalog(
                    checkNotNull(engine.externalLineCatalog(data)).decodeToString(), 0.0, 0.0, 1.0)
                val line = catalog(first).first()
                val xy = doubleArrayOf(8.0, 9.0, 11.0, 13.0)
                val edited = checkNotNull(engine.changeExternalLine(second, 4, line.handle, xy, 3))
                checkNotNull(engine.importPlan(edited))
                val erased = checkNotNull(engine.changeExternalLine(edited, 5, line.handle, xy, 3))
                checkNotNull(engine.importPlan(erased))
                check(catalog(erased).none { it.handle == line.handle })
                fun path(data: ByteArray, note: String, color: Int, id: Long, remove: Boolean) =
                    checkNotNull(engine.externalPaths(data, checkNotNull(encodeSourcePath(note, color, id, remove))))
                        .also { checkNotNull(engine.importPlan(it)) }
                val added = path(erased, "1 1 1 3 0 0 42 0 35 20\n", 4, 0L, false)
                val handle = catalog(added).first().handle
                val note = "1 1 1 3 5 0 42 0 35 20\n"
                val moved = path(added, note, 2, handle, false)
                val removed = path(moved, note, 2, handle, true)
                check(catalog(removed).none { it.handle == handle })
                check(source.readBytes().contentEquals(input))
                report.putString("cycleDigest", java.security.MessageDigest.getInstance("SHA-256")
                    .digest(removed).joinToString("") { "%02x".format(it) })
                report.putString("resultDigest", java.security.MessageDigest.getInstance("SHA-256")
                    .digest(second).joinToString("") { "%02x".format(it) })
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "compact-capacity") {
                checkCompactCapacity(targetContext, report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "plan-limit" || sceneCheck == "pen-limit") {
                checkPlanLimit(targetContext, sceneCheck == "pen-limit")
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "draft-guard" || sceneCheck == "draft-frame") {
                if (sceneCheck == "draft-frame") DeviceStorageChecks(targetContext).draftRevisions()
                checkDraftGuard(targetContext, frameOnly = sceneCheck == "draft-frame")
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "cloud-flow") {
                // In-memory HTTP responses only. No real account or connectivity changes.
                checkCloudTransfers(targetContext)
                report.putString("transfers", "PASS")
                checkLoginForm()
                report.putString("loginForm", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "recovery-identity" || sceneCheck == "share-retry") {
                checkCloudTransfers(targetContext, recoveryOnly = sceneCheck == "recovery-identity",
                    shareOnly = sceneCheck == "share-retry")
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            val survey = sceneCheck == "survey-rust"
            if (survey || sceneCheck == "photo-pin" || sceneCheck == "record-pin" || sceneCheck == "viewport" || sceneCheck == "coordinate-ui" || sceneCheck == "motion-rust") {
                checkViewport(report, survey || sceneCheck == "motion-rust", sceneCheck == "coordinate-ui", survey, sceneCheck == "record-pin", sceneCheck == "photo-pin")
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "provider-revision") {
                checkProviderRevision(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "recent-fallback") {
                checkRecentFallback(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "saved-queue") {
                checkSavedQueue(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "ram-provider") {
                checkRamProvider(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "displayed-share") {
                checkDisplayedShare(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "font-copies") {
                checkFontCopies(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "plan-line-delete") {
                checkPlanLineDelete()
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "coordinate-height") {
                checkCoordinateHeight(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "storage-retry") {
                checkStorageRetry(report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "decoder-retire") {
                checkDecoderRetirement(report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (sceneCheck == "new-tabs") {
                checkNewTabs(targetContext)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            sceneCheck?.let {
                checkSyntheticScene(targetContext, it, report)
                report.putString("sceneCheck", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (accountOnly) {
                DeviceStorageChecks(targetContext).accountIsolation(accountOnly = true)
                report.putString("accountIsolation", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (login) {
                checkLoginForm()
                report.putString("loginForm", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            if (gesture) {
                checkLineGesture()
                report.putString("lineGesture", "PASS")
                finish(Activity.RESULT_OK, report)
                return
            }
            val storage = DeviceStorageChecks(targetContext)
            storage.providerRoundTrip()
            report.putString("provider", "PASS")
            checkPhotoRecovery(targetContext, signedIn = false)
            checkPhotoRecovery(targetContext, signedIn = true)
            report.putString("photoRecovery", "PASS")
            storage.accountIsolation()
            report.putString("accountsAndLocales", "PASS")
            storage.draftRevisions()
            report.putString("drafts", "PASS")
            checkCloudTransfers(targetContext)
            report.putString("transfers", "PASS")
            if (review) {
                val intent = android.content.Intent(targetContext, AttachmentReviewActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                val page = startActivitySync(intent) as AttachmentReviewActivity
                try {
                    check(page.confirmed.await(120, java.util.concurrent.TimeUnit.SECONDS))
                    report.putString("attachmentReview", "PASS")
                } finally {
                    runOnMainSync { page.finish() }
                }
            }
            finish(Activity.RESULT_OK, report)
        } catch (failure: Throwable) {
            report.putString("failure", failure.stackTraceToString().take(2400))
            finish(Activity.RESULT_CANCELED, report)
        }
    }
}
