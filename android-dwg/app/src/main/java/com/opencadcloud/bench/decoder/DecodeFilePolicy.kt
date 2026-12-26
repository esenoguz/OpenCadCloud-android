package com.opencadcloud.bench

import java.io.File

/** Immutable capability scope, shared by all broker operations. */
internal class DecodeFilePolicy(input: File, output: File) {
    private val source = input.canonicalFile
    val target: File = output.canonicalFile
    private val suffix = Regex("(?:\\.[A-Za-z0-9_-]+)*")

    fun resolve(path: String, write: Boolean): File {
        val result = File(path).canonicalFile
        // The outline output is a virtual capability, never a general scene suffix.
        // Reject canonical aliases here as well as the exact spelling.
        val outputFile =
            result.parentFile == target.parentFile &&
                result.name.startsWith(target.name) &&
                result.name != target.name + ".outlines" &&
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
