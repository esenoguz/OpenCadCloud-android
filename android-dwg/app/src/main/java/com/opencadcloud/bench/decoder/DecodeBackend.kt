package com.opencadcloud.bench

/** Decoder-specific operations; process isolation and safety stops stay in DecodeService. */
interface DecodeBackend {
    val supportsSpill: Boolean
    fun installFileBroker()
    fun decode(input: String, output: String, sceneBytes: Long, readerBytes: Long, parallel: Boolean,
               layerOverrides: String = "", plan: ByteArray? = null, large: java.nio.ByteBuffer? = null): String
}

internal object ACadRustDecodeBackend : DecodeBackend {
    override val supportsSpill = true
    override fun installFileBroker() = NativeEngine.installFileBroker()
    override fun decode(input: String, output: String, sceneBytes: Long, readerBytes: Long, parallel: Boolean,
                        layerOverrides: String, plan: ByteArray?, large: java.nio.ByteBuffer?) =
        NativeEngine.decode(input, output, sceneBytes, readerBytes, parallel, layerOverrides, plan, large)
}
