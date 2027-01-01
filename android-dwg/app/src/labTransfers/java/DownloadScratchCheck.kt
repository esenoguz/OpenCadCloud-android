package com.opencadcloud.bench

import java.io.File
import java.nio.file.Files
import java.util.UUID
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

internal fun checkPendingDrawing(cache: File) {
    for (accepted in listOf(false, true)) {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val file = DrawingDownloadScratch.create(cache)
        val sidecar = CadTextGlyphs.sidecar(file)
        try {
            sidecar.writeText("fixture")
            var pending: (() -> Unit)? = { file.delete(); sidecar.delete(); Unit }
            owner.lifecycle.cancelPendingDrawing { pending?.invoke() }
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            check(file.exists() && sidecar.exists())
            if (accepted) pending = null
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            check(file.exists() == accepted && sidecar.exists() == accepted)
        } finally {
            file.delete()
            sidecar.delete()
        }
    }
}

internal fun checkDownloadScratch(cache: File) {
    val root = Files.createTempDirectory(cache.toPath(), "scratch-check-")
    try {
        val current = DrawingDownloadScratch.create(root.toFile())
        val folder = current.parentFile!!
        val previous = "download-${UUID.randomUUID()}-123.dwg"
        val expired = File(folder, previous)
        val sidecar = CadTextGlyphs.sidecar(expired)
        val target = root.resolve("outside").toFile()
        val old = System.currentTimeMillis() - 2 * 86400000L
        for (file in listOf(current, expired, sidecar, target)) {
            file.writeText("fixture")
            check(file.setLastModified(old))
        }
        val link = File(folder, previous.replace("123.dwg", "456.dwg")).toPath()
        Files.createSymbolicLink(link, target.toPath())
        DrawingDownloadScratch.expire(root.toFile())
        check(!expired.exists() && !sidecar.exists())
        check(Files.isSymbolicLink(link) && target.readText() == "fixture" && current.exists())
        val delayed = File(folder, previous.replace("123.dwg", "789.dwg"))
        delayed.writeText("fixture")
        val delayedGlyphs = CadTextGlyphs.sidecar(delayed)
        delayedGlyphs.writeText("fixture")
        val day = 24 * 60 * 60 * 1000L
        val firstExpiry = minOf(delayed.lastModified(), delayedGlyphs.lastModified()) + day
        val cutoff = maxOf(delayed.lastModified(), delayedGlyphs.lastModified()) + day
        DrawingDownloadScratch.expire(root.toFile(), firstExpiry - 1)
        check(delayed.exists() && delayedGlyphs.exists())
        DrawingDownloadScratch.expire(root.toFile(), cutoff)
        check(!delayed.exists() && !delayedGlyphs.exists() && current.exists())
        val other = Files.createDirectory(root.resolve("other"))
        val external = Files.createDirectory(root.resolve("external"))
        val retained = external.resolve(previous).toFile()
        retained.writeText("fixture")
        check(retained.setLastModified(old))
        Files.createSymbolicLink(other.resolve(folder.name), external)
        DrawingDownloadScratch.expire(other.toFile())
        check(retained.readText() == "fixture")
    } finally {
        // Files.walk does not follow symbolic links.
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }
}
