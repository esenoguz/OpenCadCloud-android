package com.opencadcloud.independent

import android.os.Bundle
import com.opencadcloud.bench.IDecodeFiles
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit development request; unsupported operations never fall back. */
object AnnotationServiceJob {
    @JvmStatic
    @Throws(IOException::class)
    fun run(broker: IDecodeFiles?, job: Bundle?, folder: File?, cancellation: AtomicBoolean?): AnnotationOutput.Receipt {
        require(job != null && folder != null) { "Missing job" }
        val size = job.getLong("sourceSize", -1)
        val hash = job.getByteArray("sourceSha256")
        require(size in 1..128L * 1024 * 1024 && hash != null && hash.size == 32) { "Missing source binding" }
        val operation = job.getInt("operation", -1)
        val handle = job.getLong("handle")
        val source = File(folder, "input.dwg").path
        if (job.getBoolean("list")) {
            require(operation == 0) { "Unqualified independent listing operation" }
            System.loadLibrary("cg_independent_jni")
            return BrokerAnnotationTransaction.execute(broker, source, File(folder, "markups.json").path, size, hash,
                { input, cancel -> input.list(64 * 1024 * 1024, 1_000_000, cancel) }, cancellation)
        }
        require(operation in 0..2 && (if (operation == 0) handle == 0L else handle > 0L)) { "Unqualified independent service operation" }
        val style = job.getLong("sourceTextStyle")
        val createdAt = job.getLong("createdAt", -1)
        require(operation != 0 || (style >= 0 && createdAt >= 0)) { "Invalid creation style/timestamp" }
        val rect = job.getDoubleArray("rect")
        val text = job.getString("note")
        require(rect != null && rect.size == 4 && text != null) { "Missing annotation fields" }
        val box = rect.copyOf()
        require(box.all { it.isFinite() }) { "Nonfinite rectangle" }
        require(box[2] > 0 && box[3] > 0) { "Invalid rectangle" }
        val note = text.toByteArray(Charsets.UTF_8)
        require(note.size <= 2048 && (operation == 2 || note.isNotEmpty()) && '\u0000' !in text) { "Invalid annotation text" }
        val color = job.getInt("color", 1)
        require(color in com.opencadcloud.bench.markupPalette) { "Unsupported annotation color" }
        System.loadLibrary("cg_independent_jni")
        return BrokerAnnotationTransaction.execute(broker, source, File(folder, "output.dwg").path, size, hash,
            { input, cancel ->
                when (operation) {
                    0 -> input.create(note, style, createdAt, box[0], box[1], box[2], box[3], color, 128 * 1024 * 1024, cancel).candidate
                    2 -> input.delete(handle, 128 * 1024 * 1024, cancel)
                    else -> input.update(handle, note, box[0], box[1], box[2], box[3], color, 128 * 1024 * 1024, cancel)
                }
            }, cancellation)
    }
}
