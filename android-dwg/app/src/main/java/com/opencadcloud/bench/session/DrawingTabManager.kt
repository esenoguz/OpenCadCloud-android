package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import com.opencadcloud.bench.session.DocumentTabs
import java.io.File

/** Keep tab identity separate from content hashes and disposable scene leases. */
internal class DrawingTabManager(private val context: Context) {
    private val drawingOrigins = context.getSharedPreferences("drawing-origins", Context.MODE_PRIVATE)
    private val tabCache = TabSceneCache()
    private val previews = TabPreviews()
    var displayed: PreviewSource? = null
        private set

    private fun tabBudget(): Long {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        return TabSceneCache.budget(
            DecoderMemory.sceneBytes(info.totalMem,info.availMem,info.threshold,am.isLowRamDevice),
            free, info.lowMemory || am.isLowRamDevice
        )
    }

    fun retain(tabs: DocumentTabs) {
        val files = tabs.items.mapNotNull {
            Uri.parse(it.source).takeIf { uri -> uri.scheme == "file" }?.path?.let(::File)
        }.toSet()
        previews.retain(files)
        tabCache.retain(files)
        displayed = displayed?.takeIf { it.file in files }
    }

    fun documentKey(uri: Uri): String {
        val source = drawingOrigins.getString(uri.toString(), null)?.let(Uri::parse) ?: uri
        // The Android picker and a linked tree grant can point at the same document.
        if (source.scheme == "content" && "document" in source.pathSegments) {
            runCatching {
                val id = android.provider.DocumentsContract.getDocumentId(source)
                return context.drawingStorageKey(android.provider.DocumentsContract.buildDocumentUri(source.authority, id))
            }
        }
        return context.drawingStorageKey(source)
    }

    fun clear() {
        displayed = null
        previews.clear()
        tabCache.clear()
    }

    fun capture(view: DrawingView?) {
        val current = displayed ?: return
        if (view != null && tabBudget() >= TabPreviews.RESERVE) {
            view.rememberTabFrame(previews.capture(current))
        }
    }

    fun present(original: File?, target: Uri, key: String): TabFrame? {
        val source = original?.takeIf { key.isNotEmpty() }?.let { PreviewSource(it, target.toString(), key) }
        displayed = source
        return source?.let { previews.find(it)?.frame }
    }

    private fun sceneBudget() = (tabBudget() - TabPreviews.RESERVE).coerceAtLeast(0)

    fun get(source: File, target: String) = tabCache.get(source, target, sceneBudget())

    fun put(value: TabScene, directory: SceneDirectory, target: File?) =
        tabCache.put(value, directory, target, sceneBudget())
}
