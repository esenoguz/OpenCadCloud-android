package com.opencadcloud.bench

import android.app.Service
import android.content.Intent
import android.os.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

// Phase metadata belongs to the drawing job. Log only known pipeline states.
internal fun diagnosticPhase(phase: String): String = when (phase) {
    "decode", "geometry", "cache" -> phase
    else -> "unknown"
}

object NativeEngine {
    init {
        System.loadLibrary("opencadcloud")
    }

    external fun prepareOutlines(reuse: Boolean)

    external fun decode(
        input: String,
        output: String,
        sceneBytes: Long,
        readerBytes: Long,
        parallel: Boolean,
        layerOverrides: String = "",
        plan: ByteArray? = null,
        large: java.nio.ByteBuffer? = null,
    ): String

    external fun memoryFile(): Int
    external fun sealMemory(fd: Int): Boolean
    external fun limitModelPacket(fd: Int, bytes: Int): Boolean
    external fun installFileBroker()
    external fun storageFull(): Boolean


    external fun coolMapping(buffer: java.nio.ByteBuffer)
}

open class DecodeService : Service() {
    protected open val backgroundPreparation = false
    protected open fun createBackend(): DecodeBackend =
        ACadRustDecodeBackend
    private val executor = Executors.newSingleThreadExecutor()
    private var submitted = false
    private val messenger =
        Messenger(
            object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(message: Message) {
                    if (submitted) return
                    submitted = true
                    decode(message.data)
                }
            }
        )

    override fun onBind(intent: Intent) = messenger.binder

    private fun decode(job: Bundle) {
        job.classLoader = javaClass.classLoader
        @Suppress("DEPRECATION")
        val receiver = job.getParcelable<ResultReceiver>("receiver") ?: return
        DecodeFiles.broker = IDecodeFiles.Stub.asInterface(job.getBinder("files")) ?: return
        val input = job.getString("input") ?: return
        val output = job.getString("output") ?: return
        val engine = createBackend()
        executor.execute {
            if (backgroundPreparation) {
                // Keep the UI and render threads ahead of speculative work. Android's
                // background CPU group can otherwise delay a requested layer by seconds.
                Process.setThreadPriority(if (job.getBoolean("userSelection")) Process.THREAD_PRIORITY_DEFAULT else 2)
            }
            val info = android.app.ActivityManager.MemoryInfo()
            var lowRam = false
            var ramBytes = 0L
            fun refreshMemory() {
                val values = DecodeFiles.broker.memory()
                info.totalMem = values[0]
                info.availMem = values[1]
                info.threshold = values[2]
                lowRam = values[3] != 0L
                info.lowMemory = values[4] != 0L
                ramBytes = values.getOrElse(5) { 0L }
            }
            refreshMemory()
            if (!BuildConfig.PRODUCTION) android.util.Log.i("OpenCadCloudSandbox", "isolated decoder uid=${Process.myUid()}")
            fun usedBytes(): Long =
                File("/proc/self/status").useLines { lines ->
                    lines
                        .filter { it.startsWith("VmRSS:") || it.startsWith("VmSwap:") }
                        .sumOf { it.trim().split(Regex("\\s+"))[1].toLong() * 1024L }
                }
            // MemAvailable already includes reclaimable file-backed pages. Adding RSS
            // (or swapped-out bytes) back to it double-counts those pages and ratchets
            // the budget upwards as the arena spills. Only resident private anonymous
            // growth reconstructs the RAM consumed by this decoder.
            fun anonymousBytes(): Long =
                File("/proc/self/status").useLines { lines ->
                    lines
                        .firstOrNull { it.startsWith("RssAnon:") }
                        ?.trim()
                        ?.split(Regex("\\s+"))
                        ?.get(1)
                        ?.toLong()
                        ?.times(1024L) ?: 0L
                }
            val baseline = usedBytes()
            val baselineAnon = anonymousBytes()
            val budgetMb =
                AtomicInteger(
                    DecoderMemory.budgetMb(
                        info.totalMem,
                        info.availMem,
                        info.threshold,
                        baseline,
                        baseline,
                        lowRam,
                    )
                )
            val initialBudget = budgetMb.get()
            if (!BuildConfig.PRODUCTION) android.util.Log.i(
                "OpenCadCloudMemory",
                "adaptive initialMb=$initialBudget availableMb=${info.availMem/1048576} baselineMb=${baseline/1048576}",
            )
            val monitor = Handler(Looper.getMainLooper())
            var lastPhase = ""
            var memorySample = 0
            // Monitor on the main looper, read on the decode worker.
            val phasePeaks = java.util.concurrent.atomic.AtomicLongArray(3)
            val memoryCheck =
                object : Runnable {
                    override fun run() {
                        val phase =
                            runCatching { DecodeFiles.readText(output + ".phase", 128).trim() }
                                .getOrDefault("")
                        if (phase.isNotEmpty() && phase != lastPhase) {
                            lastPhase = phase
                            receiver.send(4, Bundle().apply { putString("phase", phase) })
                        }
                        val resident = usedBytes()
                        refreshMemory()
                        val used = resident + ramBytes
                        val index = when (phase) {
                            "decode" -> 0
                            "geometry" -> 1
                            "cache" -> 2
                            else -> -1
                        }
                        if (index >= 0 && used > phasePeaks.get(index)) phasePeaks.set(index, used)
                        budgetMb.set(
                            if (BuildConfig.RAM_FIRST)
                                DecoderMemory.ramFirstBudgetMb(
                                    info.totalMem,
                                    info.availMem,
                                    info.threshold,
                                    baseline,
                                    baselineAnon,
                                    anonymousBytes() + ramBytes,
                                    lowRam,
                                )
                            else
                                DecoderMemory.budgetMb(
                                    info.totalMem,
                                    info.availMem,
                                    info.threshold,
                                    baseline,
                                    used,
                                    lowRam,
                                )
                        )
                        if (ramBytes > 0) budgetMb.set(minOf(initialBudget, budgetMb.get()))

                        if (!BuildConfig.PRODUCTION && ++memorySample % 20 == 0)
                            android.util.Log.i(
                                "OpenCadCloudMemory",
                                "phase=${diagnosticPhase(phase)} usedMb=${used/1048576} budgetMb=${budgetMb.get()} availableMb=${info.availMem/1048576} lowMemory=${info.lowMemory}",
                            )
                        if (info.lowMemory || used > budgetMb.get() * 1024L * 1024L) {
                            android.util.Log.e(
                                "OpenCadCloudMemory",
                                "STOP phase=${diagnosticPhase(phase)} usedMb=${used/1048576} budgetMb=${budgetMb.get()} availableMb=${info.availMem/1048576} lowMemory=${info.lowMemory}",
                            )
                            val phase =
                                when (
                                    runCatching { DecodeFiles.readText(output + ".phase", 128) }
                                        .getOrDefault("")
                                ) {
                                    "decode" -> "DWG okuma"
                                    "geometry" -> "geometri hazırlama"
                                    "cache" -> "görüntü hazırlama"
                                    else -> "DWG işlemi"
                                }
                            receiver.send(
                                2,
                                Bundle().apply {
                                    putString(
                                        "error",
                                        if (ramBytes > 0L)
                                            "Geçici dosyalar için depolama alanı yetersiz ve RAM sınırına ulaşıldı. Cihazda yer açıp tekrar deneyin."
                                        else
                                            "Cihazı korumak için $phase durduruldu (${budgetMb.get()} MB adaptif bütçe). Diğer uygulamaları kapatıp tekrar deneyin.",
                                    )
                                },
                            )
                            monitor.postDelayed({ Process.killProcess(Process.myPid()) }, 200)
                        } else monitor.postDelayed(this, 100)
                    }
                }
            monitor.post(memoryCheck)
            val timeoutMs =
                if (DecodeFiles.broker.size(input) > 20L * 1024 * 1024) 300000L else 120000L
            val timer = Handler(Looper.getMainLooper())
            val timeout = Runnable {
                receiver.send(
                    2,
                    Bundle().apply {
                        putString("error", "DWG işlemi ${timeoutMs/1000} saniye sınırını aştı")
                    },
                )
                Process.killProcess(Process.myPid())
            }
            timer.postDelayed(timeout, timeoutMs)
            try {
                check(!File(input).canRead()) { "Decoder must run under an isolated UID" }
                check(
                    checkSelfPermission(android.Manifest.permission.INTERNET) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    "Decoder must not hold network permission"
                }
                val metadataStarted = SystemClock.elapsedRealtime()
                val metadata =
                    runCatching {
                            val path = CadTextGlyphs.sidecar(File(input)).path
                            if (DecodeFiles.broker.size(path) >= 0)
                                JSONObject(
                                        DecodeFiles.readText(path, CadTextGlyphs.MAX_BYTES.toLong())
                                    )
                                    .getJSONObject("display")
                            else JSONObject()
                        }
                        .getOrDefault(JSONObject())
                val metadataMs = SystemClock.elapsedRealtime() - metadataStarted
                val fontsStarted = SystemClock.elapsedRealtime()
                NativeText.initialize(assets, File(input), metadata)
                val fontInitializeMs = SystemClock.elapsedRealtime() - fontsStarted
                val brokerStarted = SystemClock.elapsedRealtime()
                engine.installFileBroker()
                if (engine === ACadRustDecodeBackend && job.getBoolean("outlineCache")) {
                    NativeEngine.prepareOutlines(backgroundPreparation)
                }
                val brokerInitializeMs = SystemClock.elapsedRealtime() - brokerStarted
                val nativeStarted = SystemClock.elapsedRealtime()
                val trusted = job.getString("trustedPlan")
                val skipExternal = trusted == null && !job.getBoolean("tryExternalReader", true)
                var reused = false
                fun capability(name: String) = if (lowRam || info.lowMemory || trusted != null)
                    null else IModelPacket.Stub.asInterface(job.getBinder(name))
                val size = DecodeFiles.broker.size(input)
                // Keep existing compact scenes when available. An unclassified
                // input may still have a valid indexed scene at any supported size.
                val editBudget = IntArray(7) { -1 }
                val packet = if (skipExternal || (trusted == null && size > DecoderMemory.EXTERNAL_VIEW_BYTES)) null
                else readPlan(input, trusted, capability("modelReader"), capability("modelWriter"),
                    editBudget, { reused = true }) { viewOnly ->
                    DecoderMemory.allowLargeImport(budgetMb.get(), usedBytes() + ramBytes, lowRam || info.lowMemory, viewOnly)
                }
                val blockView = packet == null && trusted == null && !skipExternal &&
                    size in DecoderMemory.blockFileRange
                check(blockView || packet != null) {
                    "ACadRust bu DWG’yi açamadı. Orijinal dosya korundu."
                }
                var planMs = 0L
                var indexed = false
                fun render(large: java.nio.ByteBuffer?): String {
                    // A descriptor may also yield the compact, read-only pre-2000 format.
                    indexed = large != null && large.remaining() >= 4 &&
                        large.get(0) == 'O'.code.toByte() && large.get(1) == 'C'.code.toByte() &&
                        large.get(2) == 'L'.code.toByte()
                    val compact = if (large == null || indexed) packet else {
                        require(large.remaining().toLong() in 4..DecoderMemory.EXTERNAL_VIEW_BYTES)
                        ByteArray(large.remaining()).also { large.get(it) }
                    }
                    planMs = SystemClock.elapsedRealtime() - nativeStarted
                    return engine.decode(
                        input, output,
                        DecoderMemory.sceneBytes(info.totalMem, info.availMem, info.threshold, lowRam),
                        if (BuildConfig.RAM_FIRST) DecoderMemory.readerBytes(budgetMb.get()) else 0,
                        BuildConfig.PARALLEL_PREPARE, job.getString("layerOverrides").orEmpty(),
                        compact, large.takeIf { indexed },
                    )
                }
                val json = JSONObject(if (blockView) {
                    val headroom = DecoderMemory.readerBytes(budgetMb.get()) - usedBytes() - ramBytes
                    check(!lowRam && !info.lowMemory && headroom >= 768L * 1024 * 1024) {
                        "Bu çizimi görüntülemek için yeterli bellek yok."
                    }
                    DecodeFiles.broker.open(input, android.system.OsConstants.O_RDONLY).use { file ->
                        com.opencadcloud.acadrust.CadEngine.readLarge(file.fd, headroom, ::render)
                    }
                } else render(null))
                if (editBudget[0] == 1) json.put("indexedEdit", true)
                if (editBudget[0] >= 0) json.put("editBudget", org.json.JSONArray(editBudget))
                if (indexed) json.put("blockView", true).put("blockFormat", SceneCache.BLOCK_FORMAT)
                if (engine === ACadRustDecodeBackend && NativeEngine.storageFull()) {
                    receiver.send(2, Bundle().apply { putBoolean("storageFull", true) })
                    return@execute
                }
                // A rejected packet may contain an untranslated native diagnostic.
                if (json.optString("error").isNotEmpty()) {
                    if (BuildConfig.DEBUG) android.util.Log.w("OccScene", json.optString("error").take(160))
                    json.put("error", "Sahne hatası")
                }
                json.put("nativeCallWallMs", SystemClock.elapsedRealtime() - nativeStarted)
                json.put("dwgReader", "ACadRust")
                json.put("planMs", planMs)
                if (reused) json.put("modelPacketReused", true)
                json.put("metadataReadMs", metadataMs)
                json.put("fontInitializeMs", fontInitializeMs)
                json.put("brokerInitializeMs", brokerInitializeMs)
                json.put("fallbackStyleCount", NativeText.fallbackStyles.size)
                json.put("webStrokeStyles", NativeText.strokeStyles)
                json.put("webStrokeGlyphs", NativeText.strokeGlyphsUsed)
                json.put("fallbackGlyphs", NativeText.fallbackGlyphsUsed)
                json.put("monochromeOutlineFallbacks", NativeText.monochromeOutlineFallbacks)
                json.put("bundledStrokeLoads", NativeText.bundledStrokeLoads)
                json.put("bundledStrokeLoadMs", NativeText.bundledStrokeLoadMs)
                // Fallback selection does not prove that Android produced a visible outline.
                json.put("missingGlyphSamples", org.json.JSONArray().apply {
                    for (sample in NativeText.missingGlyphDiagnostics) put(org.json.JSONObject().apply {
                        put("codePoint", sample.codePoint)
                        put("reason", sample.reason)
                        put("androidHasGlyph", sample.androidHasGlyph)
                        put("measuredAdvance", sample.measuredAdvance.toDouble())
                    })
                })
                json.put("missingGlyphSamplesTruncated", NativeText.missingGlyphDiagnosticsTruncated)
                json.put("memoryBudgetMb", budgetMb.get())
                json.put("initialMemoryBudgetMb", initialBudget)
                if (!BuildConfig.PRODUCTION) android.util.Log.i("OpenCadCloudMemory",
                    "sampledPeakMiB decode="+phasePeaks.get(0)/1048576+
                    " geometry="+phasePeaks.get(1)/1048576+" cache="+phasePeaks.get(2)/1048576)
                json.put(
                    "memoryPolicy",
                    if (BuildConfig.RAM_FIRST && engine.supportsSpill) "ram-first-adaptive-spill"
                    else if (BuildConfig.RAM_FIRST) "ram-first-adaptive-no-spill"
                    else "adaptive-70-reserve-lowram45",
                )
                if (!BuildConfig.PRODUCTION) json.put(
                    "nativePeakKb",
                    File("/proc/self/status")
                        .readLines()
                        .firstOrNull { it.startsWith("VmHWM:") }
                        ?.trim(),
                )
                // Layer names belong to the document. Keep them out of logs and split large
                // inventories before crossing the isolated decoder's Binder boundary.
                val layers = JSONObject()
                for (key in listOf("layers", "gpuMaterials", "gpuMasks")) {
                    json.remove(key)?.let { layers.put(key, it) }
                }
                val unused = json.remove("unusedLayers")
                if (!BuildConfig.PRODUCTION) android.util.Log.i("OpenCadCloudDecode", json.toString())
                if (unused != null) json.put("unusedLayers", unused)
                // Background packets reuse the open inventory, but their material
                // indices and blocked switches are specific to this traversal.
                if (backgroundPreparation) layers.remove("layers")
                if (layers.length() != 0) {
                    layers.toString().chunked(32768).forEach { chunk ->
                        receiver.send(5, Bundle().apply { putString("layers", chunk) })
                    }
                }
                receiver.send(1, Bundle().apply { putString("json", json.toString()) })
            } catch (e: Throwable) {
                receiver.send(
                    2,
                    Bundle().apply {
                        putString("error", e.message ?: "DWG okuma hatası")
                        if (engine === ACadRustDecodeBackend && runCatching { NativeEngine.storageFull() }.getOrDefault(false))
                            putBoolean("storageFull", true)
                    },
                )
            } finally {
                monitor.removeCallbacks(memoryCheck)
                timer.removeCallbacks(timeout)
                runCatching {
                    DecodeFiles.broker.alter(output + ".raw", null)
                    DecodeFiles.broker.alter(output + ".phase", null)
                }
            }
        }
    }

    // Native allocators may retain freed pages. Ending this private process releases them all.
    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }
}
