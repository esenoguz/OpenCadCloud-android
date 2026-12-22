package com.opencadcloud.bench

import java.io.File
import java.util.concurrent.Executor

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
                        val prior = previous.parentFile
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
