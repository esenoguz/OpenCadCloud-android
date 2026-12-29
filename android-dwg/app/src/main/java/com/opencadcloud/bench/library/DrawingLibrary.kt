package com.opencadcloud.bench

import java.io.File
import java.io.FileNotFoundException

/** User-facing library; old content-addressed saves remain in place. */
internal class DrawingLibrary(private val root: File) {
    init {
        check(root.isDirectory || root.mkdirs())
    }

    fun file(id: String): File {
        val base = root.canonicalFile
        val candidate = if (id == "root") base else File(base, id).canonicalFile
        if (candidate != base && !candidate.toPath().startsWith(base.toPath()))
            throw FileNotFoundException("Outside drawing library")
        if (id != "root" && (id.startsWith("/") || id.split('/', '\\').any { it == ".." }))
            throw FileNotFoundException("Invalid document")
        return candidate
    }

    fun id(file: File): String =
        if (file.canonicalFile == root.canonicalFile) "root"
        else file.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath

    fun entries(id: String): List<File> {
        val parent = file(id)
        if (!parent.isDirectory) throw FileNotFoundException("Folder unavailable")
        return parent
            .listFiles()
            .orEmpty()
            .flatMap { item ->
                if (id == "root" && item.isDirectory && item.name.matches(Regex("[a-f0-9]{64}")))
                    item.listFiles().orEmpty().filter {
                        it.isFile && it.extension.equals("dwg", true)
                    }
                else listOf(item)
            }
            .filter {
                val safe = runCatching { file(id(it)) == it.canonicalFile }.getOrDefault(false)
                safe &&
                    !it.name.startsWith(".") &&
                    (it.isDirectory || it.extension.equals("dwg", true))
            }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    // The provider creates a new library instance per request. Share the lock
    // across requests so two copies cannot reserve the same visible name.
    private companion object {
        val publicationLock = Any()
    }

    private fun availableName(parentId: String, name: String, folder: Boolean): String {
        val parent = file(parentId)
        val visible = entries(parentId).mapTo(hashSetOf()) { it.name.lowercase() }
        val stem = if (folder) name else File(name).nameWithoutExtension
        val extension = if (folder) "" else ".dwg"
        var candidate = name
        var suffix = 1
        while (candidate.lowercase() in visible || File(parent, candidate).exists()) {
            candidate = "$stem (${suffix++})$extension"
        }
        return candidate
    }

    fun create(parentId: String, name: String, folder: Boolean): File = synchronized(publicationLock) {
        val parent = file(parentId)
        require(parent.isDirectory)
        require(
            name.isNotBlank() &&
                name !in listOf(".", "..") &&
                !name.startsWith(".") &&
                name.none { it == '/' || it == '\\' || it.code < 32 }
        )
        require(!name.matches(Regex("[a-f0-9]{64}")))
        require(folder || name.endsWith(".dwg", true)) { "Only DWG files are supported" }
        val target = File(parent, availableName(parentId, name, folder))
        file(id(target))
        check(if (folder) target.mkdir() else target.createNewFile())
        target
    }
}
