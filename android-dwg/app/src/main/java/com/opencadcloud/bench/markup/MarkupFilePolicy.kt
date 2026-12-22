package com.opencadcloud.bench

import java.io.File

/** Capabilities for one disposable job. Inputs are immutable even to the writer. */
internal class MarkupFilePolicy(root: File) {
    private val folder = root.canonicalFile
    private val names =
        setOf(
            "input.dwg",
            "donor.dwg",
            "donor.dwg.annotation.json",
            "donor.dwg.ac15.json",
            "donor.dwg.before-block.json",
            "donor.dwg.after-block.json",
            "donor.dwg.before-layer.json",
            "donor.dwg.after-layer.json",
            "donor.dwg.before-model.json",
            "donor.dwg.after-model.json",
            "output.dwg",
            "markups.json",
        )

    fun resolve(path: String, write: Boolean): File {
        val file = File(path).canonicalFile
        require(
            file.parentFile == folder && file.name in names && (!write || file.name != "input.dwg")
        ) {
            "File outside markup capabilities"
        }
        return file
    }
}
