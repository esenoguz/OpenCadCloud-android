package com.opencadcloud.bench

internal object ACadSharpNative {
    init { System.loadLibrary("acadbridge") }
    @JvmStatic external fun installFileBroker()
    @JvmStatic external fun decode(fd: Int, output: String, sceneBytes: Long, readerBytes: Long): String
    @JvmStatic external fun coolMapping(buffer: java.nio.ByteBuffer)
}

/** Preview backend; the existing service enforces isolation, RSS and timeout stops. */
internal class ACadSharpDecodeBackend : DecodeBackend {
    override val supportsSpill = false
    override var onPreview: ((Double, Int) -> Unit)? = null
    @Volatile private var latestReaderBudget = Long.MAX_VALUE
    override fun readerBudget(bytes: Long) { latestReaderBudget = bytes.coerceAtLeast(0) }
    override fun installFileBroker() = ACadSharpNative.installFileBroker()
    override fun decode(input: String, output: String, sceneBytes: Long, readerBytes: Long, parallel: Boolean): String {
        val bound = minOf(if (readerBytes > 0) readerBytes else sceneBytes, latestReaderBudget)
        return DecodeFiles.broker.open(input, android.system.OsConstants.O_RDONLY).use { source ->
            ACadSharpNative.decode(source.fd, output, sceneBytes, bound)
        }
    }
}
