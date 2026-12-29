package com.opencadcloud.bench

import java.io.File
import java.security.MessageDigest

/**
 * Private copies stay outside the DocumentsProvider tree and the upload queue.
 * Encoding ownership in the path also protects a copy if the process dies before
 * its recent-file alias is committed. Never use a server ID as a path component.
 */
internal class CloudRecovery(syncRoot: File) {
    private val root = File(syncRoot, "recovery")

    private fun key(value: String) =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).digestHex()

    fun accountRoot(owner: String): File = File(root, key(owner))

    fun exists() = root.isDirectory

    fun contains(file: File) = file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())

    fun store(owner: String, project: String): LocalDrawings =
        LocalDrawings(File(accountRoot(owner), key(project)))

    fun priorStore(owner: String, original: File): LocalDrawings {
        // Another failed save of an existing recovery must retain the same project.
        val project = requireNotNull(original.canonicalFile.parentFile?.parentFile)
        check(project.parentFile == accountRoot(owner).canonicalFile) { "Oturum değişti." }
        // Preserve the app's original URI spelling across /data/user/0 and /data/data aliases.
        return LocalDrawings(File(accountRoot(owner), project.name))
    }

    fun files(owner: String): List<File> =
        accountRoot(owner).listFiles().orEmpty()
            .filter { it.isDirectory }
            .flatMap { LocalDrawings(it).list() }
            .sortedBy { it.name.lowercase() }
            .map { it.file }
}
