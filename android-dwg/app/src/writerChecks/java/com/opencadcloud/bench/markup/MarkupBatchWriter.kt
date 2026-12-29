package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.Executor

/** Big-endian, length-delimited UTF-8. Keep the private Binder message comfortably bounded. */
internal object MarkupBatchPacket {
    const val MAX_BYTES = MARKUP_PAYLOAD_LIMIT
    private const val VERSION = 1

    fun encode(signature: String, drawing: Boolean, items: List<MarkupWrite>): ByteArray? {
        if (items.size !in 2..256 || !MarkupVersions.supports(signature)) return null
        if (items.any { it.erasePenHandle != 0L }) return null
        // A donor can create only one layer. Split mixed-layer requests at the serial writer.
        if (drawing) {
            fun textLayer(item: MarkupWrite) =
                item.note.startsWith("6 ") || item.note.endsWith("\nTEXT_FRAME")
            if (items.any { textLayer(it) != textLayer(items.first()) }) return null
        }
        val bytes = ByteArrayOutputStream()
        val stream = DataOutputStream(bytes)
        stream.writeInt(VERSION)
        stream.writeInt(if (drawing) 3 else 0)
        stream.writeInt(items.size)
        for (item in items) {
            // Only pen polylines and MText boxes use additive drafting batches.
            if (drawing && !item.note.startsWith("1 ") && !item.note.startsWith("6 ")) return null
            val text = item.note.toByteArray(Charsets.UTF_8)
            val limit = if (drawing) 32768 else 2048
            require(text.size in 1..limit && !text.contains(0) && item.color in markupPalette)
            require(item.rect.size == 4 && item.rect.all(Double::isFinite) && item.rect[2] > 0 && item.rect[3] > 0)
            if (bytes.size() + 40 + text.size > MAX_BYTES) return null
            stream.writeInt(item.color)
            item.rect.forEach(stream::writeDouble)
            stream.writeInt(text.size)
            stream.write(text)
        }
        return bytes.toByteArray()
    }
}

/** Serial, bounded temporary storage; caller publishes only the final verified output. */
internal class MarkupBatchWriter(
    private val io: Executor,
    private val write: (File, MarkupWrite, (String?) -> Unit) -> Unit,
) {
    fun run(folder: File, items: List<MarkupWrite>, done: (String?) -> Unit) {
        require(items.isNotEmpty())
        fun next(index: Int, previous: File) {
            io.execute {
                val step = File(folder, "batch-$index")
                try {
                    check(step.mkdir())
                    val input = File(step, "input.dwg")
                    // Keep the bound source intact. Only private verified intermediates can move.
                    if (index == 0) previous.copyTo(input)
                    else {
                        val prior = requireNotNull(previous.parentFile)
                        check(
                            prior.canonicalFile.parentFile == folder.canonicalFile &&
                                prior.name == "batch-${index-1}"
                        )
                        Files.move(previous.toPath(), input.toPath())
                        prior.deleteRecursively()
                    }
                    write(step, items[index]) { problem ->
                        if (problem != null) done(problem)
                        else if (index + 1 < items.size) next(index + 1, File(step, "output.dwg"))
                        else
                            io.execute {
                                try {
                                    Files.move(File(step, "output.dwg").toPath(), File(folder, "output.dwg").toPath())
                                    step.deleteRecursively()
                                    done(null)
                                } catch (e: Exception) {
                                    done(e.message ?: "Toplu kayıt hazırlanamadı.")
                                }
                            }
                    }
                } catch (e: Exception) {
                    done(e.message ?: "Toplu kayıt hazırlanamadı.")
                }
            }
        }
        next(0, File(folder, "input.dwg"))
    }
}

internal fun MarkupWriter.run(
    folder: File,
    rect: DoubleArray,
    note: String,
    color: Int = 1,
    done: (String?) -> Unit,
) = execute(folder, rect, note, false, 0, 0, color, done)

internal fun MarkupWriter.change(
    folder: File,
    rect: DoubleArray,
    note: String,
    handle: Long,
    delete: Boolean,
    color: Int = 1,
    done: (String?) -> Unit,
) = execute(folder, rect, note, false, if (delete) 2 else 1, handle, color, done)

internal fun MarkupWriter.batch(
    folder: File, items: List<MarkupWrite>, drawing: Boolean, packet: ByteArray?,
    io: Executor, allowSerialFallback: Boolean = true, done: (String?) -> Unit,
) {
    fun single(step: File, item: MarkupWrite, callback: (String?) -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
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
