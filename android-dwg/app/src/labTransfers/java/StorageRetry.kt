package com.opencadcloud.bench

import android.app.ActivityManager
import android.app.Instrumentation
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Only the final scene marker gets a full device. No real storage is exhausted. */
internal fun Instrumentation.checkStorageRetry(report: Bundle) {
    val context = targetContext
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "storage-retry").toFile()
    val app = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(root.name, mode)
    }
    val worker = Executors.newSingleThreadExecutor()
    val storage = HandlerThread("lab-storage").apply { start() }
    val key = "b".repeat(64)
    val output = File(root, "$key.scene")
    val directory = SceneDirectory(root, key)
    val missing = Uri.fromFile(File(root, "expired.dwg"))
    val opener = DrawingOpenCoordinator(app, RecentDrawings(File(root, "history")), LocalDrawings(File(root, "plans")))
    try {
        val bytes = context.assets.open("synthetic/engineering-labels.dwg").use { it.readBytes() }
        val input = File(root, "input.dwg").apply { writeBytes(bytes) }
        val hash = CadTextGlyphs.sha256(input)
        val copy = File(root, "saved.dwg").apply { writeBytes(bytes) }
        val alias = Uri.fromFile(copy)
        val origins = app.getSharedPreferences("drawing-origins", 0)
        check(origins.edit().putString(alias.toString(), missing.toString()).commit())
        val retry = DrawingOpenCoordinator.RamRetry(missing, "expired.dwg", hash, copy)
        val disk = DecodeFileBroker(context, input, output)
        val full = object : IDecodeFiles.Stub() {
            @Volatile var hit = false
            override fun open(path: String, flags: Int): ParcelFileDescriptor {
                if (path != output.path || (flags and OsConstants.O_ACCMODE) == OsConstants.O_RDONLY)
                    return disk.open(path, flags)
                return context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_WRITE_ONLY,
                    object : ProxyFileDescriptorCallback() {
                        override fun onGetSize() = 0L
                        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                            hit = true
                            throw ErrnoException("write", OsConstants.ENOSPC)
                        }
                        override fun onRelease() = Unit
                    },
                    Handler(storage.looper),
                )
            }
            override fun alter(source: String, destination: String?) = disk.alter(source, destination)
            override fun temporary() = disk.temporary()
            override fun size(path: String) = disk.size(path)
            override fun memory() = disk.memory()
        }
        fun decode(source: File, files: IDecodeFiles, expectFull: Boolean): Bundle {
            val done = CountDownLatch(1)
            var code = -1
            var result: Bundle? = null
            val layers = StringBuilder()
            val job = DecodeConnection(context, {}, { done.countDown() })
            try {
                runOnMainSync {
                    job.bind(Bundle().apply {
                        putString("input", source.path)
                        putString("output", output.path)
                        putString("layerOverrides", "ordered:")
                        putBinder("files", files.asBinder())
                    }) { what, data ->
                        if (what == 5) layers.append(data?.getString("layers").orEmpty())
                        if (what == 1 || what == 2) {
                            code = what
                            result = data
                            job.finish(what == 1)
                            done.countDown()
                        }
                    }
                }
                check(done.await(60, TimeUnit.SECONDS))
                check(code == (if (expectFull) 2 else 1)) { "code=$code marker=${full.hit} error=${result?.getString("error") ?: result?.getString("json")?.take(90)}" }
                return checkNotNull(result).apply { putString("metadata", layers.toString()) }
            } finally {
                runOnMainSync { job.finish() }
            }
        }
        val failure = decode(input, full, true)
        check(full.hit && failure.getBoolean("storageFull") && !disk.storageFull)
        disk.endDecode(false, directory)
        check(directory.retainedFiles().none { it.exists() })
        check(runCatching { opener.retryInput(retry) { it != alias } }.isFailure)
        RamScene().use { ram ->
            val source = opener.retryInput(retry) { it == alias || it == missing }
            val reader = SceneInput(ram::input)
            val staged = File(root, "ram.dwg")
            val info = opener.describe(source, retry.name, true)
            val memory = opener.stage(source, null, staged, info.sizeHint, ram, reader, retry) { true }
            check(memory.hash == hash && !staged.exists())
            val broker = DecodeFileBroker(context, staged, output, ram)
            val result = decode(staged, broker, false)
            broker.endDecode(true, directory)
            val json = JSONObject(result.getString("json")!!)
            check(json.getString("dwgReader") == "ACadRust" && !json.has("error"))
            val metadata = JSONObject(result.getString("metadata")!!)
            for (field in listOf("layers", "gpuMaterials", "gpuMasks"))
                metadata.opt(field)?.let { json.put(field, it) }
            json.put("layerFormat", GpuLayers.FORMAT).put("layerSpec", "")
            val renderer = RendererController(context.getSystemService(ActivityManager::class.java),
                output, ram, reader, worker) { true }
            val prepared = renderer.prepare(json, false, null, directory, true)
            check(prepared.data.volatileStorage && json.getInt("textOutlines") == 2)
            // After the decoder's descriptors close, a palette-only switch
            // must still hide and restore both the line and its precise picks.
            ram.close()
            val layers = json.drawingLayers()
            val frame = layers.single { it.name == "Frame" }
            val scale = json.getDouble("modelScale")
            val at = MeasurePoint((10.0 - json.getDouble("modelOriginX")) / scale,
                -json.getDouble("modelOriginY") / scale)
            val radius = .001 / scale
            val snaps = prepared.snaps
            val gpu = checkNotNull(prepared.data.gpuLayers)
            val initial = gpu.palette.copyOf()
            val endpoint = checkNotNull(snaps.nearest(at, radius))
            val variants = LayerScenes(context)
            variants.attach(null, null, layers, LayerVisibility(), "", prepared)
            fun select(value: LayerVisibility) {
                var selected: RendererController.Prepared? = null
                variants.select(value) { selected = it }
                check(selected === prepared)
            }
            select(LayerVisibility().change(listOf(frame), false))
            check(!gpu.palette.contentEquals(initial))
            check(snaps.nearest(at, radius) == null && snaps.nearestGeometry(at, radius) == null)
            select(LayerVisibility())
            check(gpu.palette.contentEquals(initial))
            check(snaps.nearest(at, radius)?.point == endpoint.point)
            report.putString("ramLayers", "palette and picks hidden and restored without reopening")
            check(directory.retainedFiles().none { it.exists() })
        }
        check(input.readBytes().contentEquals(bytes) && copy.readBytes().contentEquals(bytes))
        check(!File(missing.path!!).exists())
        report.putString("storage", "ENOSPC at scene close, verified copy reopened in RAM")
    } finally {
        storage.quitSafely()
        worker.shutdownNow()
        context.deleteSharedPreferences(root.name)
        root.deleteRecursively()
    }
}
