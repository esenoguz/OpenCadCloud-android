package com.opencadcloud.bench

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Count hard-linked snapshots once. Never follow a link into a different storage area. */
internal class DrawingStorage {
    private val seen = mutableSetOf<Any>()
    private val unkeyed = mutableMapOf<Long, MutableList<File>>()

    fun bytes(root: File): Long {
        val attrs = try {
            Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.io.IOException) {
            return 0
        }
        if (attrs.isDirectory) return root.listFiles().orEmpty().sumOf(::bytes)
        if (!attrs.isRegularFile) return 0
        val key = attrs.fileKey()
        if (key != null) {
            if (!seen.add(key)) return 0
        } else {
            // Some providers do not supply an inode key. Only compare equal sizes.
            val peers = unkeyed.getOrPut(attrs.size()) { mutableListOf() }
            if (peers.any { runCatching { Files.isSameFile(it.toPath(), root.toPath()) }.getOrDefault(false) })
                return 0
            peers.add(root)
        }
        return attrs.size()
    }

    fun report(context: Context): Map<String, Long> {
        val files = context.filesDir
        val protectedRoot = context.noBackupFilesDir
        val preferences = File(context.applicationInfo.dataDir, "shared_prefs")
        return linkedMapOf(
            "Dosyalarım" to bytes(File(files, "drawings")),
            "Çevrimdışı" to bytes(File(files, "drawing-sync")),
            "Son açılanlar" to bytes(File(files, "recent-drawings")),
            "Taslaklar" to preferences.listFiles().orEmpty()
                .filter { it.name.startsWith("drawing-drafts") }.sumOf(::bytes),
            "Kurtarma yedekleri" to (bytes(File(files, "markup-recovery")) + bytes(File(protectedRoot, "markup-jobs"))),
            "Geçici paylaşımlar" to bytes(File(context.cacheDir, "shared-drawings")),
            "Görüntü önbelleği" to bytes(File(protectedRoot, "drawing-scenes")),
        )
    }
}

@Composable
internal fun DrawingStorageEntry(idle: Boolean) {
    val context = LocalContext.current.applicationContext
    var open by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    Entry(ui("Depolama yönetimi"), ui("Depolama kullanımı"), "file") { open = true }
    if (!open) return
    val report by produceState<Map<String, Long>?>(null, revision) {
        value = withContext(Dispatchers.IO) { DrawingStorage().report(context) }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(ui("Depolama yönetimi")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (report == null || clearing) LinearProgressIndicator()
                report?.let { rows ->
                    for ((label, size) in rows + ("Toplam" to rows.values.sum())) {
                        Row(Modifier.fillMaxWidth()) {
                            Text(ui(label), Modifier.weight(1f))
                            Text(Formatter.formatFileSize(context, size))
                        }
                    }
                    TextButton(
                        enabled = idle && !clearing && rows.getValue("Görüntü önbelleği") > 0,
                        onClick = {
                            clearing = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        SceneCache.clearGenerated(context.noBackupFilesDir)
                                    }
                                    revision++
                                } finally {
                                    clearing = false
                                }
                            }
                        },
                    ) { Text(ui("Görüntü önbelleği") + " · " + ui("Temizle")) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(ui("Kapat")) } },
    )
}
