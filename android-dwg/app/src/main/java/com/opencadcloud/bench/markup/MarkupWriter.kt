package com.opencadcloud.bench

import android.app.Service
import android.content.*
import android.os.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Executor

// Only an unsupported *pre-publication* donor layout may select the serial path.
// Timeouts, memory stops and preservation failures are terminal.
private const val SERIAL_REQUIRED = "serial-required"

internal object MarkupNative {
    init {
        System.loadLibrary("cgwriterio")
    }

    private val legacyWriter by lazy { System.loadLibrary("cgmarkup") }
    fun loadLegacyWriter() { legacyWriter }

    external fun installFileBroker()
    /** Platform SHA-256, scoped to the same broker capabilities as the writer. */
    @JvmStatic fun fingerprint(path: String): ByteArray {
        val descriptor = checkNotNull(DecodeFiles.broker.open(path, 0))
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val size = stream.channel.size()
            require(size in 6..128L * 1024 * 1024)
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                check(total <= size)
                hash.update(buffer, 0, count)
            }
            check(total == size && stream.channel.size() == size)
            val digest = hash.digest()
            if (BuildConfig.DEBUG) android.util.Log.i("OpenCadCloudMarkup", "Source fingerprint bytes=$size sha256=${digest.joinToString("") { "%02x".format(it) }}")
            java.nio.ByteBuffer.allocate(40).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putLong(size).put(digest).array()
        }
    }

    external fun list(input: ByteArray, output: ByteArray, mode: Int): Boolean
    external fun batch(input: ByteArray, donor: ByteArray, output: ByteArray, packet: ByteArray): String

    external fun write(
        input: ByteArray,
        donor: ByteArray,
        output: ByteArray,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        note: ByteArray,
        operation: Int,
        handle: Long,
        color: Int,
    ): String
}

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
                                                    "Markup kaydı için yeterli bellek yok. Orijinal dosya korundu.",
                                                )
                                            },
                                        )
                                    Process.killProcess(Process.myPid())
                                } else monitor.postDelayed(this, 250)
                            }
                        }
                    monitor.post(checkMemory)
                    executor.execute {
                        var needsSerial = false
                        val error =
                            runCatching {
                                    val folder = File(job.getString("folder")!!)
                                    val source = File(folder, "input.dwg")
                                    require(
                                        DecodeFiles.broker.size(source.path) in
                                            1..128L * 1024 * 1024
                                    )
                                    require(!job.containsKey("backend")) { "Unsupported annotation backend" }
                                    MarkupNative.loadLegacyWriter()
                                    MarkupNative.installFileBroker()
                                    if (job.getBoolean("list")) {
                                        check(
                                            MarkupNative.list(
                                                source.path.toByteArray(),
                                                File(folder, "markups.json").path.toByteArray(),
                                                job.getInt("operation"),
                                            )
                                        )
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
                                    MarkupNative.installFileBroker()
                                    val packet = job.getByteArray("batch")
                                    val problem = if (packet != null) {
                                        require(operation == 0 && handle == 0L && packet.size in 1..MarkupBatchPacket.MAX_BYTES)
                                        MarkupNative.batch(
                                            source.path.toByteArray(),
                                            File(folder, "donor.dwg").path.toByteArray(),
                                            output.path.toByteArray(),
                                            packet,
                                        )
                                    } else {
                                        MarkupNative.write(
                                            source.path.toByteArray(),
                                            File(folder, "donor.dwg").path.toByteArray(),
                                            output.path.toByteArray(),
                                            rect[0],
                                            rect[1],
                                            rect[2],
                                            rect[3],
                                            bytes,
                                            operation,
                                            handle,
                                            job.getInt("color", 1),
                                        )
                                    }
                                    if (packet != null && problem == SERIAL_REQUIRED) {
                                        needsSerial = true
                                        return@runCatching
                                    }
                                    check(problem.isEmpty()) { problem }
                                    check(
                                        DecodeFiles.broker.size(output.path) in
                                            1..128L * 1024 * 1024
                                    ) {
                                        "Output size exceeds drawing limit"
                                    }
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
                                when {
                                    error != null -> 1
                                    needsSerial -> 2
                                    else -> 0
                                },
                                Bundle().apply {
                                    putString(
                                        "error",
                                        if (error == null) ""
                                        else
                                            "Bu DWG için kayıpsız kayıt doğrulanamadı. Orijinal dosya korundu.",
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

internal class MarkupWriter(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

    fun run(
        folder: File,
        rect: DoubleArray,
        note: String,
        color: Int = 1,
        done: (String?) -> Unit,
    ) = execute(folder, rect, note, false, 0, 0, color, done)

    fun change(
        folder: File,
        rect: DoubleArray,
        note: String,
        handle: Long,
        delete: Boolean,
        color: Int = 1,
        done: (String?) -> Unit,
    ) = execute(folder, rect, note, false, if (delete) 2 else 1, handle, color, done)

    fun drawing(
        folder: File,
        payload: String,
        color: Int,
        done: (String?) -> Unit,
        handle: Long = 0,
        delete: Boolean = false,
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
        )

    fun coordinates(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 7, 0, 1, done)

    fun pens(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 8, 0, 1, done)

    fun drawings(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 3, 0, 1, done)

    fun list(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 0, 0, 1, done)

    fun batch(
        folder: File, items: List<MarkupWrite>, drawing: Boolean, packet: ByteArray?,
        io: Executor, allowSerialFallback: Boolean = true, done: (String?) -> Unit,
    ) {
        fun single(step: File, item: MarkupWrite, callback: (String?) -> Unit) {
            main.post {
                try {
                    if (drawing) {
                        val handle = item.erasePenHandle
                        this.drawing(step, item.note, item.color, callback, handle, handle > 0)
                    } else run(step, item.rect, item.note, item.color, callback)
                } catch (e: Exception) {
                    callback(e.message ?: "Toplu kayıt başlatılamadı.")
                }
            }
        }
        fun serial() = MarkupBatchWriter(io, ::single).run(folder, items, done)
        when {
            items.size == 1 -> single(folder, items.single(), done)
            packet == null -> serial()
            else -> execute(folder, doubleArrayOf(0.0, 0.0, 1.0, 1.0), "batch", false, 0, 0, 1,
                { result -> if (result == SERIAL_REQUIRED && allowSerialFallback) serial() else done(result) }, packet)
        }
    }

    private fun execute(
        folder: File,
        rect: DoubleArray,
        note: String,
        listing: Boolean,
        operation: Int,
        handle: Long,
        color: Int,
        done: (String?) -> Unit,
        packet: ByteArray? = null,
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
                                                putInt("color", color)
                                                putInt("operation", operation)
                                                putLong("handle", handle)
                                                putString("folder", folder.path)
                                                putDoubleArray("rect", rect)
                                                putString("note", note)
                                                if (packet != null) putByteArray("batch", packet)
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
