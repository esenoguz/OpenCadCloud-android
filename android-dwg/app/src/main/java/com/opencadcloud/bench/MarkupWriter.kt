package com.opencadcloud.bench

import android.app.Service
import android.content.*
import android.os.*
import java.io.File
import java.util.concurrent.Executors

internal object MarkupNative {
    init {
        System.loadLibrary("cgwriterio")
    }

    private val legacyWriter by lazy { System.loadLibrary("cgmarkup") }
    fun loadLegacyWriter() { legacyWriter }

    external fun installFileBroker()
    external fun legacyWriterLoaded(): Boolean
    external fun listAcadSharp(input: ByteArray, output: ByteArray, drawings: Boolean): String
    external fun addDraftAcadSharp(input: ByteArray, output: ByteArray, payload: ByteArray, color: Int, handle: Long): String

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

    external fun updateAcadSharp(
        input: ByteArray, output: ByteArray, x: Double, y: Double,
        width: Double, height: Double, note: ByteArray, handle: Long, color: Int,
    ): String

    external fun deleteAcadSharp(input: ByteArray, output: ByteArray, handle: Long, drawing: Boolean): String
    external fun addAcadSharp(
        input: ByteArray, output: ByteArray, x: Double, y: Double,
        width: Double, height: Double, note: ByteArray, createdAt: Long, color: Int,
    ): String

    external fun list(input: ByteArray, output: ByteArray, drawing: Boolean): Boolean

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
                        val error =
                            runCatching {
                                    val folder = File(job.getString("folder")!!)
                                    val source = File(folder, "input.dwg")
                                    require(
                                        DecodeFiles.broker.size(source.path) in
                                            1..128L * 1024 * 1024
                                    )
                                    val backend = job.getString("backend")
                                    require(backend == null || backend == "independent-ac1018" || backend == "acadsharp-update" || backend == "acadsharp-delete" || backend == "acadsharp-add" || backend == "acadsharp-list" || backend == "acadsharp-draft-add" || backend == "acadsharp-draft-update" || backend == "acadsharp-draft-delete")
                                    if (backend == "acadsharp-list") {
                                        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
                                        require(job.getBoolean("list") && job.getInt("operation") in listOf(0, 3))
                                        MarkupNative.installFileBroker()
                                        val problem = MarkupNative.listAcadSharp(source.path.toByteArray(), File(folder,"markups.json").path.toByteArray(), job.getInt("operation") == 3)
                                        check(problem.isEmpty()) { problem }
                                        return@runCatching
                                    }
                                    if (backend == "acadsharp-update" || backend == "acadsharp-delete" || backend == "acadsharp-add" || backend == "acadsharp-draft-add" || backend == "acadsharp-draft-update" || backend == "acadsharp-draft-delete") {
                                        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
                                        val expectedOperation = when (backend) { "acadsharp-delete" -> 2; "acadsharp-add" -> 0; "acadsharp-draft-add" -> 3; "acadsharp-draft-update" -> 4; "acadsharp-draft-delete" -> 5; else -> 1 }
                                        require(!job.getBoolean("list") && job.getInt("operation") == expectedOperation)
                                    }
                                    if (backend == "independent-ac1018") {
                                        check(BuildConfig.DEBUG && BuildConfig.INDEPENDENT_ANNOTATIONS) {
                                            "Independent annotations require an explicit development build"
                                        }
                                        com.opencadcloud.independent.AnnotationServiceJob.run(
                                            DecodeFiles.broker, job, folder, finished,
                                        )
                                        return@runCatching
                                    }
                                    if (backend == null) MarkupNative.loadLegacyWriter()
                                    MarkupNative.installFileBroker()
                                    if (job.getBoolean("list")) {
                                        check(
                                            MarkupNative.list(
                                                source.path.toByteArray(),
                                                File(folder, "markups.json").path.toByteArray(),
                                                job.getInt("operation") == 3,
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
                                    val problem =
                                        if (backend == "acadsharp-draft-add" || backend == "acadsharp-draft-update") MarkupNative.addDraftAcadSharp(
                                            source.path.toByteArray(), output.path.toByteArray(), bytes, job.getInt("color", 1), if (operation == 4) handle else 0,
                                        ) else if (backend == "acadsharp-add") MarkupNative.addAcadSharp(
                                            source.path.toByteArray(), output.path.toByteArray(),
                                            rect[0], rect[1], rect[2], rect[3], bytes,
                                            System.currentTimeMillis() / 1000, job.getInt("color", 1),
                                        ) else if (backend == "acadsharp-delete" || backend == "acadsharp-draft-delete") MarkupNative.deleteAcadSharp(
                                            source.path.toByteArray(), output.path.toByteArray(), handle, operation == 5,
                                        ) else if (backend == "acadsharp-update") MarkupNative.updateAcadSharp(
                                            source.path.toByteArray(), output.path.toByteArray(),
                                            rect[0], rect[1], rect[2], rect[3], bytes, handle, job.getInt("color", 1),
                                        ) else MarkupNative.write(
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
                                    check(problem.isEmpty()) { problem }
                                    if (BuildConfig.DEBUG && backend?.startsWith("acadsharp-") == true) {
                                        val legacyLoaded = MarkupNative.legacyWriterLoaded()
                                        android.util.Log.i("OpenCadCloudMarkup", "ACadSharp operation=$operation legacyWriterLoaded=$legacyLoaded")
                                    }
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
                                if (error == null) 0 else 1,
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

    /** Explicit development backend; source binding is captured by the save coordinator. */
    fun changeAcadSharp(
        folder: File, rect: DoubleArray, note: String, handle: Long, color: Int = 1, delete: Boolean = false, done: (String?) -> Unit,
    ) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        execute(folder, rect.copyOf(), note, false, if (delete) 2 else 1, handle, color, done, acadSharpUpdate = true)
    }

    fun addAcadSharp(folder: File, rect: DoubleArray, note: String, color: Int = 1, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        execute(folder, rect.copyOf(), note, false, 0, 0, color, done, acadSharpUpdate = true)
    }

    fun addDraftAcadSharp(folder: File, payload: String, color: Int, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        execute(folder, doubleArrayOf(0.0,0.0,1.0,1.0), payload, false, 3, 0, color, done, acadSharpUpdate = true)
    }

    fun updateDraftAcadSharp(folder: File, payload: String, handle: Long, color: Int, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        require(handle > 0)
        execute(folder, doubleArrayOf(0.0,0.0,1.0,1.0), payload, false, 4, handle, color, done, acadSharpUpdate = true)
    }

    fun deleteDraftAcadSharp(folder: File, payload: String, handle: Long, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        require(handle > 0)
        execute(folder, doubleArrayOf(0.0,0.0,1.0,1.0), payload, false, 5, handle, 1, done, acadSharpUpdate = true)
    }

    /** Explicit development backend; source binding is captured by the save coordinator. */
    fun changeIndependent(
        folder: File, rect: DoubleArray, note: String, handle: Long, delete: Boolean,
        color: Int, sourceSize: Long, sourceSha256: ByteArray, done: (String?) -> Unit,
    ) {
        check(BuildConfig.DEBUG && BuildConfig.INDEPENDENT_ANNOTATIONS)
        require(sourceSize in 1..128L * 1024 * 1024 && sourceSha256.size == 32)
        execute(
            folder, rect.copyOf(), note, false, if (delete) 2 else 1, handle, color,
            done, sourceSize, sourceSha256.copyOf(),
        )
    }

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

    /** Style zero uses the hash-bound source header; explicit styles are verified by native code. */
    fun createIndependent(
        folder: File, rect: DoubleArray, note: String, color: Int,
        sourceSize: Long, sourceSha256: ByteArray, sourceTextStyle: Long, createdAt: Long,
        done: (String?) -> Unit,
    ) {
        check(BuildConfig.DEBUG && BuildConfig.INDEPENDENT_ANNOTATIONS)
        require(sourceSize in 1..128L * 1024 * 1024 && sourceSha256.size == 32)
        require(sourceTextStyle >= 0L && createdAt >= 0L)
        execute(folder, rect.copyOf(), note, false, 0, 0, color, done,
            sourceSize, sourceSha256.copyOf(), sourceTextStyle, createdAt)
    }

    fun drawings(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 3, 0, 1, done)

    fun list(folder: File, done: (String?) -> Unit) =
        execute(folder, doubleArrayOf(), "", true, 0, 0, 1, done)

    fun listAcadSharp(folder: File, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        execute(folder, doubleArrayOf(), "", true, 0, 0, 1, done, acadSharpUpdate = true)
    }

    fun drawingsAcadSharp(folder: File, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER)
        execute(folder, doubleArrayOf(), "", true, 3, 0, 1, done, acadSharpUpdate = true)
    }

    fun listIndependent(folder: File, sourceSize: Long, sourceSha256: ByteArray, done: (String?) -> Unit) {
        check(BuildConfig.DEBUG && BuildConfig.INDEPENDENT_ANNOTATIONS)
        require(sourceSize in 1..128L * 1024 * 1024 && sourceSha256.size == 32)
        execute(folder, doubleArrayOf(), "", true, 0, 0, 1, done, sourceSize, sourceSha256.copyOf())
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
        sourceSize: Long? = null,
        sourceSha256: ByteArray? = null,
        sourceTextStyle: Long? = null,
        createdAt: Long? = null,
        acadSharpUpdate: Boolean = BuildConfig.DEBUG && BuildConfig.ACADSHARP_READER,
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
                        if (code == 0) null else data?.getString("error") ?: "DWG kaydedilemedi."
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
                                                if (acadSharpUpdate) putString("backend", if (listing) "acadsharp-list" else when (operation) {
                                                    5 -> "acadsharp-draft-delete"; 4 -> "acadsharp-draft-update"; 3 -> "acadsharp-draft-add"; 0 -> "acadsharp-add"; 2 -> "acadsharp-delete"; else -> "acadsharp-update"
                                                })
                                                if (sourceSha256 != null) {
                                                    putString("backend", "independent-ac1018")
                                                    putLong("sourceSize", checkNotNull(sourceSize))
                                                    putByteArray("sourceSha256", sourceSha256)
                                                    sourceTextStyle?.let { putLong("sourceTextStyle", it) }
                                                    createdAt?.let { putLong("createdAt", it) }
                                                }
                                                putBoolean("list", listing)
                                                putInt("color", color)
                                                putInt("operation", operation)
                                                putLong("handle", handle)
                                                putString("folder", folder.path)
                                                putDoubleArray("rect", rect)
                                                putString("note", note)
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
