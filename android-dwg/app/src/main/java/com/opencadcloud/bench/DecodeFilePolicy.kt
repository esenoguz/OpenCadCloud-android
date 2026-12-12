package com.opencadcloud.bench

import java.io.File

/** Immutable capability scope, shared by all broker operations. */
internal class DecodeFilePolicy(input: File, output: File) {
    private val source = input.canonicalFile
    val target: File = output.canonicalFile
    private val suffix = Regex("(?:\\.[A-Za-z0-9_-]+)*")

    fun resolve(path: String, write: Boolean): File {
        val result = File(path).canonicalFile
        val outputFile =
            result.parentFile == target.parentFile &&
                result.name.startsWith(target.name) &&
                suffix.matches(result.name.removePrefix(target.name))
        require(
            outputFile ||
                (!write && (result == source || result == File(source.path + ".cad.json")))
        ) {
            "Decoder file capability denied"
        }
        return result
    }
}
