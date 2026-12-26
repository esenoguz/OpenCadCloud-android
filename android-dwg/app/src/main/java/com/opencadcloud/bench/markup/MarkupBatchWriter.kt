package com.opencadcloud.bench

import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.Executor

/** Big-endian, length-delimited UTF-8. Keep the private Binder message comfortably bounded. */
internal object MarkupBatchPacket {
    const val MAX_BYTES = 384 * 1024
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
                val step = File(folder, "batch-$index").apply { mkdirs() }
                try {
                    previous.copyTo(File(step, "input.dwg"))
                    if (index > 0) {
                        val prior = requireNotNull(previous.parentFile)
                        check(
                            prior.canonicalFile.parentFile == folder.canonicalFile &&
                                prior.name == "batch-${index-1}"
                        )
                        prior.deleteRecursively()
                    }
                    write(step, items[index]) { problem ->
                        if (problem != null) done(problem)
                        else if (index + 1 < items.size) next(index + 1, File(step, "output.dwg"))
                        else
                            io.execute {
                                try {
                                    File(step, "output.dwg").copyTo(File(folder, "output.dwg"))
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
