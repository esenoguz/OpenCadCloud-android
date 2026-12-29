package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The decoder returns its palette separately from the scene report. Never load
 * indexed vertex colors without the matching palette and blocked layer set. */
internal fun validOrderedLayerReport(report: JSONObject, spec: String, key: String): Boolean {
    if (report.opt("orderedGpu") != true || report.opt("layerFormat") != GpuLayers.FORMAT ||
        report.opt("layerSpec") != spec || report.opt("exactKey") != key ||
        !SceneCache.validReport(report::opt)) return false
    // The foreground drawing keeps its origin and scale on a layer swap.
    // Check the decoded values as well as the requested key on cache hits.
    val frame = spec.substringAfter(';', "").replace(',', ':').drawingFrame() ?: return false
    if (report.optDouble("modelOriginX") != frame[0] ||
        report.optDouble("modelOriginY") != frame[1] ||
        report.optDouble("modelScale") != frame[2]) return false
    val materials = report.optJSONArray("gpuMaterials") ?: return false
    val masks = report.optJSONArray("gpuMasks") ?: return false
    if (materials.length() == 0 && report.optInt("segments") > 0) return false
    for (index in 0 until masks.length()) {
        val handle = masks.opt(index) as? String ?: return false
        if (handle.isEmpty() || !handle.all { it in '0'..'9' }) return false
    }
    return true
}

/** A separate isolated process keeps cancellation independent of foreground DWG opens. */
class LayerDecodeService : DecodeService() {
    override val backgroundPreparation = true
}

/** Main-thread API. A superseded layer request never calls its completion handler. */
internal class LayerPreparation(context: Context) {
    private companion object {
        // Serialize publication, verification and eviction across activity recreations.
        val serial = Mutex()
        const val CACHE_BYTES = 512L * 1024 * 1024
        const val RESERVE = 512L * 1024 * 1024
        const val FORMAT = "ordered-v${GpuLayers.FORMAT}-dwg95"
        const val MAX_PALETTE_CHARS = 16 * 1024 * 1024
    }

    private val app = context.applicationContext
    private var current: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private var idle: DecoderConnection? = null
    private val expire = Runnable { releaseIdle() }

    /** Start the isolated process while the list is visible. No input or broker
     * is sent until staging and scene cache verification have completed. */
    fun prime() {
        val manager = app.getSystemService(ActivityManager::class.java)
        if (Build.VERSION.SDK_INT < 29 || manager.isLowRamDevice || idle != null) return
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        if (memory.lowMemory || memory.availMem - memory.threshold < 512L * 1024 * 1024) return
        val process = DecoderConnection()
        if (process.bind()) {
            idle = process
            main.postDelayed(expire, 8_000)
        }
    }

    private fun takeIdle(): DecoderConnection? {
        main.removeCallbacks(expire)
        val process = idle
        idle = null
        if (process?.lost == true) {
            process.close()
            return null
        }
        return process
    }

    private fun releaseIdle() {
        takeIdle()?.close()
    }

    /** Main looper only. Each decoder accepts at most one job. */
    private inner class DecoderConnection : ServiceConnection {
        val connected = CompletableDeferred<IBinder?>()
        val reply = CompletableDeferred<String?>()
        var lost = false
            private set

        fun bind(): Boolean = runCatching {
            val intent = Intent(app, LayerDecodeService::class.java)
            val flags = Context.BIND_AUTO_CREATE
            if (Build.VERSION.SDK_INT >= 29)
                app.bindIsolatedService(intent, flags, "layer" + System.nanoTime(), app.mainExecutor, this)
            else app.bindService(intent, this, flags)
        }.getOrDefault(false)

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            connected.complete(binder)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            lost = true
            connected.complete(null)
            reply.complete(null)
        }

        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

        fun close() {
            connected.cancel()
            reply.cancel()
            runCatching { app.unbindService(this) }
        }
    }

    private fun executor(name: String) = Executors.newSingleThreadExecutor { task ->
        Thread({
            Process.setThreadPriority(5)
            task.run()
        }, name)
    }

    fun start(
        original: File, revision: String, spec: String, userSelection: Boolean,
        done: (RendererController.Prepared?) -> Unit,
    ) {
        cancelCurrent()
        val task = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            val prepared = try {
                serial.withLock {
                    executor("CAD-Layers").asCoroutineDispatcher().use { worker ->
                        withTimeoutOrNull(330_000L) {
                            withContext(worker) {
                                if (userSelection) Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                                prepare(original, revision, spec, userSelection) { scene ->
                                    // Submit the ready scene before writing the index and section CRCs.
                                    withContext(Dispatchers.Main.immediate) {
                                        if (isActive && current === owner) {
                                            // done may start the next warm-up synchronously. Let this
                                            // completed scene finish publishing under the same mutex.
                                            current = null
                                            done(scene)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (isActive && current === owner) {
                current = null
                done(prepared)
            }
        }
        current = task
        task.start()
    }

    fun cancel() {
        releaseIdle()
        cancelCurrent()
    }

    private fun cancelCurrent() {
        val task = current
        current = null
        task?.cancel()
    }

    private suspend fun prepare(
        original: File, revision: String, spec: String, userSelection: Boolean,
        ready: suspend (RendererController.Prepared) -> Unit,
    ): RendererController.Prepared? {
        val job = currentCoroutineContext()
        val manager = app.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        if (info.lowMemory || DecoderMemory.sceneBytes(
                info.totalMem, info.availMem, info.threshold, manager.isLowRamDevice,
            ) < RenderScene.MIN_SCENE_BYTES) return null
        val source = TabFileStamp.read(original) ?: return null
        val sidecar = CadTextGlyphs.sidecar(original)
        val fonts = TabFileStamp.read(sidecar)
        fun unchanged() = job.isActive && TabFileStamp.read(original) == source &&
            TabFileStamp.read(sidecar) == fonts
        // Reclaim interrupted jobs even after a process kill. This directory
        // belongs only to layer preparation, never to originals or saved work.
        val scratch = File(app.cacheDir, "layer-preparation")
        if (!scratch.mkdirs() && !Files.isDirectory(scratch.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val expired = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        scratch.listFiles()?.forEach { path ->
            if (path.name.startsWith("job-") && path.lastModified() < expired &&
                Files.isDirectory(path.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                path.deleteRecursively()
            }
        }
        val cache = File(scratch, "exact").takeIf {
            it.mkdir() || Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
        val stageSpace = RESERVE + source.bytes + (fonts?.bytes ?: 0L).coerceAtMost(CadTextGlyphs.MAX_BYTES.toLong())
        if (cache != null) SceneCache.makeRoom(cache, "", stageSpace, CACHE_BYTES)
        if (scratch.usableSpace < stageSpace) return null
        val root = Files.createTempDirectory(scratch.toPath(), "job-").toFile()
        try {
            val input = File(root, "input.dwg")
            val coordinator = DrawingOpenCoordinator(
                app, RecentDrawings(File(app.filesDir, "recent-drawings")), LocalDrawings(File(app.filesDir, "drawings")),
            )
            // Stage, hash and validate only the matching CAD font sidecar. No recent-file registration.
            val staged = coordinator.stage(Uri.fromFile(original), null, input, source.bytes, null, null) {
                job.isActive
            }
            if (!staged.hash.equals(revision, ignoreCase = true) || !unchanged()) return null
            // staged.key includes the verified DWG digest and matching glyph sidecar.
            val key = layerCacheKey(staged.key, "$FORMAT/$spec")
            val outlines = OutlineCache.forDrawing(app, staged.key)
            val verifier = executor("CAD-LayerIndex")
            try {
                fun output(folder: File) = File(folder, "$key.scene")
                fun load(folder: File, directory: SceneDirectory, report: JSONObject, cached: Boolean) =
                    RendererController(manager, output(folder), null, null, verifier) { job.isActive }
                        .prepare(report, cached, mapped = null, directory = directory, quiet = false)
                        .copy(layerReport = report.layerDiagnostics())

                if (cache != null) {
                    val saved = SceneDirectory(cache, key)
                    val hit = try {
                        saved.read { job.isActive }?.let { raw ->
                            val metadata = JSONObject(raw)
                            if (validOrderedLayerReport(metadata, spec, key)) load(cache, saved, metadata, true)
                            else null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SceneMemoryException) {
                        throw e
                    } catch (_: Exception) {
                        // A damaged cache entry is a miss. Never decode into a mapped file.
                        null
                    }
                    if (!unchanged()) return null
                    if (hit != null) {
                        SceneCache.touch(cache, key)
                        DrawingCacheManager(app).trim(cache, key, outlines)
                        return hit
                    }
                }
                val workspace = SceneCache.workspaceBytes(source.bytes)
                if (cache != null) SceneCache.reclaimForOpen(cache, "-", workspace)
                if (!job.isActive || scratch.usableSpace < workspace) return null
                // SceneDirectory checks the directory name as well as the section key.
                val work = if (cache == null) root else File(root, cache.name).also { check(it.mkdir()) }
                val packetReader = ModelPackets.reader(staged.hash)
                val broker = DecodeFileBroker(app, input, output(work), outlineCache = outlines)
                val report = try {
                    val decoded = decode(input, output(work), spec, broker, userSelection, staged, packetReader) ?: return null
                    decoded.put("layerFormat", GpuLayers.FORMAT).put("layerSpec", spec).put("exactKey", key)
                    if (!validOrderedLayerReport(decoded, spec, key)) return null
                    if (!unchanged()) return null
                    broker.commitOutlines()
                    decoded
                } finally {
                    packetReader?.close()
                    broker.retire()
                    broker.discardOutlines()
                }
                if (!unchanged()) return null
                val directory = SceneDirectory(work, key)
                val scene = load(work, directory, report, false)
                if (!unchanged()) return null
                if (cache != null) {
                    ready(scene)
                    if (job.isActive) {
                        retain(cache, key, directory, report, scene.snaps) { job.isActive }
                        DrawingCacheManager(app).trim(cache, key, outlines)
                    }
                }
                return scene
            } finally {
                verifier.shutdown()
            }
        } finally {
            // All sections are read or mapped before prepare returns. Unlink only this job's files.
            root.deleteRecursively()
        }
    }

    /** Move complete files, never truncate a section still mapped by a displayed scene. */
    private fun retain(
        cache: File, key: String, staged: SceneDirectory, report: JSONObject, snaps: SnapIndex,
        active: () -> Boolean,
    ) {
        val files = staged.retainedFiles()
        if (files.sumOf { it.length() } > CACHE_BYTES ||
            cache.usableSpace < RESERVE + SnapIndex.MAX_INDEX_BYTES + (2L shl 20)) return
        if (!staged.writeTree(snaps) || !active()) return
        if (!staged.commit(report.toString(), active)) return
        val bytes = files.sumOf { it.length() }
        if (bytes > CACHE_BYTES || !active()) return
        val destination = SceneDirectory(cache, key)
        destination.invalidate()
        destination.discardIncomplete()
        SceneCache.makeRoom(cache, "", RESERVE, CACHE_BYTES - bytes)
        val existing = cache.listFiles()?.sumOf { it.length() } ?: return
        if (existing > CACHE_BYTES - bytes || cache.usableSpace < RESERVE) return
        try {
            // retainedFiles ends in the .occ record. Until its atomic rename no reader can hit.
            for (file in files) {
                if (!active()) return
                Files.move(file.toPath(), File(cache, file.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            SceneCache.touch(cache, key)
        } finally {
            destination.discardIncomplete()
        }
    }

    private suspend fun decode(
        input: File, output: File, spec: String, broker: DecodeFileBroker, userSelection: Boolean, staged: DrawingOpenCoordinator.Staged,
        packetReader: ModelPackets.Job?,
    ): JSONObject? {
        val chunks = ArrayList<String>()
        val raw = withContext(Dispatchers.Main.immediate) {
            val process = (if (userSelection) takeIdle() else null)
                ?: DecoderConnection().takeIf { it.bind() } ?: return@withContext null
            val reply = process.reply
            var remaining = MAX_PALETTE_CHARS
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    if (!reply.isActive) return
                    when (code) {
                        5 -> {
                            val chunk = data?.getString("layers")
                            if (chunk.isNullOrEmpty() || chunk.length > remaining) {
                                reply.complete(null)
                                return
                            }
                            remaining -= chunk.length
                            chunks.add(chunk)
                        }
                        1 -> reply.complete(data?.getString("json"))
                        2 -> reply.complete(null)
                    }
                }
            }
            try {
                val binder = process.connected.await() ?: return@withContext null
                Messenger(binder).send(Message.obtain().apply {
                    data = Bundle().apply {
                        putString("input", input.path)
                        putString("trustedPlan", trustedPlan(app, staged.hash))
                        putBoolean("tryExternalReader", staged.tryExternalReader)
                        packetReader?.let { putBinder("modelReader", it) }
                        putString("output", output.path)
                        putString("layerOverrides", "ordered:$spec")
                        putBoolean("outlineCache", true)
                        putBoolean("userSelection", userSelection)
                        putParcelable("receiver", receiver)
                        putBinder("files", broker)
                    }
                })
                reply.await()
            } finally {
                process.close()
            }
        } ?: return null
        if (broker.storageFull || chunks.isEmpty()) return null
        val report = JSONObject(raw)
        val palette = JSONObject(chunks.joinToString(""))
        report.put("gpuMaterials", palette.getJSONArray("gpuMaterials"))
        report.put("gpuMasks", palette.getJSONArray("gpuMasks"))
        return report
    }
}
