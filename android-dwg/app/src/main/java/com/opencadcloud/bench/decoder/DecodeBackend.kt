package com.opencadcloud.bench

/** Decoder-specific operations; process isolation and safety stops stay in DecodeService. */
interface DecodeBackend {
    val supportsSpill: Boolean
    fun installFileBroker()
    fun readerBudget(bytes: Long)
    fun decode(input: String, output: String, sceneBytes: Long, readerBytes: Long, parallel: Boolean,
               layerOverrides: String = ""): String
}

internal object LegacyDecodeBackend : DecodeBackend {
    override val supportsSpill = true
    override fun installFileBroker() = NativeEngine.installFileBroker()
    override fun readerBudget(bytes: Long) = NativeEngine.readerBudget(bytes)
    override fun decode(input: String, output: String, sceneBytes: Long, readerBytes: Long, parallel: Boolean,
                        layerOverrides: String) =
        NativeEngine.decode(input, output, sceneBytes, readerBytes, parallel, layerOverrides)
}
