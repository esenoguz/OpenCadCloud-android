package com.opencadcloud.bench

import android.app.Service
import android.content.*
import android.os.*
import java.io.File
import java.util.concurrent.Executors

// Bound each isolated writer request well below the Binder transaction limit.
internal const val MARKUP_PAYLOAD_LIMIT = 384 * 1024
private const val SAVE_MEMORY_ERROR = "Markup kaydı için yeterli bellek yok. Orijinal dosya korundu."
internal const val SERIAL_REQUIRED = "serial-required"
internal const val UNSUPPORTED_DWG_SAVE = "Bu DWG için kayıpsız kayıt doğrulanamadı. Orijinal dosya korundu."

/** A separate, short-lived process: no writer/runtime allocation in the viewer. */
class MarkupService : Service() {
    private var submitted = false
    private val executor = Executors.newSingleThreadExecutor()
    private val messenger =
        Messenger(
            object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(msg: Message) {
                    if (submitted) return
                    submitted = true
                    val job = msg.data
                    job.classLoader = javaClass.classLoader
                    @Suppress("DEPRECATION")
                    val reply = job.getParcelable<ResultReceiver>("reply") ?: return
                    DecodeFiles.broker =
                        IDecodeFiles.Stub.asInterface(job.getBinder("files")) ?: return
                    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                    val monitor = Handler(Looper.getMainLooper())
                    fun residentBytes() =
                        File("/proc/self/status").useLines { lines ->
                            lines
                                .filter { it.startsWith("VmRSS:") || it.startsWith("VmSwap:") }
                                .sumOf { it.trim().split(Regex("\\s+"))[1].toLong() * 1024 }
                        }
                    val baseline = residentBytes()
                    val initial = DecodeFiles.broker.memory()
                    val budget =
                        DecoderMemory.budgetMb(
                            initial[0],
                            initial[1],
                            initial[2],
                            baseline,
                            baseline,
                            initial[3] != 0L,
                        ) * 1024L * 1024L
                    val checkMemory =
                        object : Runnable {
                            override fun run() {
                                if (finished.get()) return
                                val current = DecodeFiles.broker.memory()
                                if (current[4] != 0L || residentBytes() > budget) {
                                    android.util.Log.w(
                                        "OpenCadCloudMarkup",
                                        "Memory stop: used=${residentBytes()} budget=$budget systemLow=${current[4]}",
                                    )
                                    if (finished.compareAndSet(false, true))
                                        reply.send(
                                            1,
                                            Bundle().apply {
                                                putString(
                                                    "error",
                                                    SAVE_MEMORY_ERROR,
                                                )
                                            },
                                        )
                                    Process.killProcess(Process.myPid())
                                } else monitor.postDelayed(this, 250)
                            }
                        }
                    val indexedScene = job.getBoolean("indexedScene")
                    var memoryDenied = false
                    fun allowLargeEdit(bytes: Long): Boolean {
                        val current = DecodeFiles.broker.memory()
                        val used = residentBytes()
                        val lowRam = current[3] != 0L
                        val currentBudget = DecoderMemory.budgetMb(
                            current[0], current[1], current[2], baseline, used, lowRam,
                        ) * 1024L * 1024L
                        return DecoderMemory.allowLargeEdit(
                            minOf(budget, currentBudget), used, lowRam || current[4] != 0L, bytes, indexedScene,
                        ).also { if (!it) memoryDenied = true }
                    }
                    monitor.post(checkMemory)
                    executor.execute {
                        val error =
                            runCatching {
                                    val folder = File(job.getString("folder")!!)
                                    val source = File(folder, "input.dwg")
                                    require(DecodeFiles.broker.size(source.path) > 0)
                                    require(!job.containsKey("backend")) { "Unsupported annotation backend" }
                                    if (job.getBoolean("list")) {
                                        val key = job.getString("verifiedCatalog")
                                        val mode = job.getInt("operation")
                                        val catalog = File(folder, "markups.json").path
                                        if (key != null) {
                                            writePlanCatalog(source.path, key, mode, catalog)
                                            return@runCatching
                                        }
                                        check(tryExternalCatalog(source.path, catalog, mode, indexedScene, ::allowLargeEdit))
                                        return@runCatching
                                    }
                                    val externalPayload = job.getByteArray("externalPayload")
                                    if (externalPayload != null) {
                                        require(!job.getBoolean("list") && !job.containsKey("batch") &&
                                            job.getInt("operation") == 0 && job.getLong("handle") == 0L &&
                                            !job.getBoolean("allowExternalLine"))
                                        val kind = ExternalMarkup.Kind.valueOf(requireNotNull(job.getString("externalKind")))
                                        check(tryExternalMarkup(source.path, File(folder, "output.dwg").path,
                                            ExternalMarkup(kind, externalPayload), indexedScene, ::allowLargeEdit,
                                            job.getLong("visibleLayer")))
                                        return@runCatching
                                    }
                                    val bytes = job.getString("note")!!.toByteArray(Charsets.UTF_8)
                                    val operation = job.getInt("operation")
                                    val handle = job.getLong("handle")
                                    require(
                                        operation in 0..5 &&
                                            (operation == 0 || operation == 3 || handle > 0)
                                    )
                                    require(
                                        (bytes.isNotEmpty() || operation == 2) &&
                                            bytes.size <= (if (operation >= 3) 32768 else 2048) &&
                                            !bytes.contains(0)
                                    )
                                    val rect = job.getDoubleArray("rect")!!
                                    require(
                                        rect.size == 4 &&
                                            rect.all { it.isFinite() } &&
                                            rect[2] > 0 &&
                                            rect[3] > 0
                                    )
                                    val output = File(folder, "output.dwg")
                                    val packet = job.getByteArray("batch")
                                    val external = packet == null && job.getBoolean("allowExternalLine") &&
                                        tryExternalLine(
                                            source.path, output.path, job.getString("note")!!,
                                            job.getInt("color", 1), operation, handle, indexedScene, ::allowLargeEdit,
                                            job.getLong("visibleLayer"),
                                        )
                                    // The Rust writer uses DecodeFiles directly and verifies staged bytes.
                                    check(external)
                                }
                                .exceptionOrNull()
                        monitor.removeCallbacks(checkMemory)
                        if (error != null)
                            android.util.Log.w(
                                "OpenCadCloudMarkup",
                                "Preservation gate rejected output",
                                error,
                            )
                        if (finished.compareAndSet(false, true))
                            reply.send(
                                if (error == null) 0 else 1,
                                Bundle().apply {
                                    putString(
                                        "error",
                                        if (error == null) ""
                                        else if (memoryDenied) SAVE_MEMORY_ERROR else UNSUPPORTED_DWG_SAVE,
                                    )
                                },
                            )
                    }
                }
            }
        )

    override fun onBind(intent: Intent) = messenger.binder

    override fun onUnbind(intent: Intent): Boolean {
        executor.shutdownNow()
        Process.killProcess(Process.myPid())
        return false
    }
}

internal class MarkupWriter(
    private val context: Context,
    private val verifiedCatalog: String? = null,
    private val indexedScene: Boolean = false,
    private val visibleLayer: Long = 0L,
) {
    private val main = Handler(Looper.getMainLooper())

    fun drawing(
        folder: File,
        payload: String,
        color: Int,
        done: (String?) -> Unit,
        handle: Long = 0,
        delete: Boolean = false,
        allowExternalLine: Boolean = false,
    ) =
        execute(
            folder,
            doubleArrayOf(0.0, 0.0, 1.0, 1.0),
            payload,
            false,
            if (handle == 0L) 3 else if (delete) 5 else 4,
            handle,
            color,
            done,
            allowExternalLine = allowExternalLine,
        )

    fun coordinates(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 7, 0, 1, done)

    fun pens(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 8, 0, 1, done)

    fun drawings(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 3, 0, 1, done)

    fun list(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 0, 0, 1, done)

    fun external(folder: File, command: ExternalMarkup, done: (String?) -> Unit) {
        require(verifiedCatalog == null && command.payload.size in 1..MARKUP_PAYLOAD_LIMIT)
        execute(folder, doubleArrayOf(0.0, 0.0, 1.0, 1.0), "external", false, 0, 0, 1, done, external = command)
    }

    internal fun execute(
        folder: File,
        rect: DoubleArray,
        note: String,
        listing: Boolean,
        operation: Int,
        handle: Long,
        color: Int,
        done: (String?) -> Unit,
        packet: ByteArray? = null,
        allowExternalLine: Boolean = false,
        external: ExternalMarkup? = null,
    ) {
        var finished = false
        var bound = false
        lateinit var connection: ServiceConnection
        lateinit var timeout: Runnable
        fun finish(error: String?) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            if (bound) {
                bound = false
                runCatching { context.unbindService(connection) }
            }
            done(error)
        }
        timeout = Runnable { finish("Kayıt zaman aşımına uğradı. Orijinal dosya korundu.") }
        val reply =
            object : ResultReceiver(main) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    finish(
                        when {
                            code == 0 -> null
                            code == 2 && packet != null -> SERIAL_REQUIRED
                            else -> data?.getString("error") ?: "DWG kaydedilemedi."
                        }
                    )
                }
            }
        connection =
            object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    runCatching {
                            Messenger(binder)
                                .send(
                                    Message.obtain().apply {
                                        data =
                                            Bundle().apply {
                                                putBoolean("list", listing)
                                                putBoolean("indexedScene", indexedScene)
                                                if (visibleLayer > 0L) putLong("visibleLayer", visibleLayer)
                                                if (listing) putString("verifiedCatalog", verifiedCatalog)
                                                putInt("color", color)
                                                putInt("operation", operation)
                                                putBoolean("allowExternalLine", allowExternalLine)
                                                putLong("handle", handle)
                                                putString("folder", folder.path)
                                                putDoubleArray("rect", rect)
                                                putString("note", note)
                                                if (packet != null) putByteArray("batch", packet)
                                                if (external != null) {
                                                    putString("externalKind", external.kind.name)
                                                    putByteArray("externalPayload", external.payload)
                                                }
                                                putParcelable("reply", reply)
                                                putBinder(
                                                    "files",
                                                    MarkupFileBroker(context, folder),
                                                )
                                            }
                                    }
                                )
                        }
                        .onFailure { finish("Kayıt motoruna bağlanılamadı.") }
                }

                override fun onServiceDisconnected(name: ComponentName) =
                    finish("Kayıt tamamlanamadı. Orijinal dosya korundu.")

                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

                override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            }
        bound =
            context.bindService(
                Intent(context, MarkupService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        if (bound) main.postDelayed(timeout, 300_000) else finish("Kayıt motoru başlatılamadı.")
    }
}

/** Exact job-file allowlist. The native writer has no account, original-file or network access. */
internal class MarkupFileBroker(context: Context, root: File) : IDecodeFiles.Stub() {
    private val policy = MarkupFilePolicy(root)
    private val manager = context.getSystemService(android.app.ActivityManager::class.java)

    override fun open(path: String, flags: Int): ParcelFileDescriptor {
        val writing =
            flags and android.system.OsConstants.O_ACCMODE != android.system.OsConstants.O_RDONLY ||
                flags and
                    (android.system.OsConstants.O_CREAT or android.system.OsConstants.O_TRUNC) != 0
        val file = policy.resolve(path, writing)
        val fd =
            android.system.Os.open(file.path, flags or android.system.OsConstants.O_NOFOLLOW, 384)
        return try {
            ParcelFileDescriptor.dup(fd)
        } finally {
            android.system.Os.close(fd)
        }
    }

    override fun size(path: String) =
        policy.resolve(path, false).let { if (it.isFile) it.length() else -1 }

    override fun temporary(): ParcelFileDescriptor =
        throw SecurityException("No unbounded temporary storage")

    override fun alter(source: String, destination: String?): Int =
        throw SecurityException("No source mutation")

    override fun memory(): LongArray {
        val info = android.app.ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return longArrayOf(
            info.totalMem,
            info.availMem,
            info.threshold,
            if (manager.isLowRamDevice) 1 else 0,
            if (info.lowMemory) 1 else 0,
        )
    }
}
