package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Use the generated dense_block --near source only. No account or provider writes. */
internal fun checkCompactCapacity(context: Context, report: Bundle) {
    val fixture = File(context.cacheDir, "dense-near.dwg")
    val hash = "cf4c116089ac057ccc04dcee551d03bb193d6da5b195a0d85f916dece4f89765"
    check(fixture.length() == 61161L && CadTextGlyphs.sha256(fixture) == hash)
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "capacity-").toFile()
    val prefs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val app = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = root
        override fun getNoBackupFilesDir() = root
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences("${root.name}-$key".also { prefs.add(it) }, mode)
    }
    val verifier = Executors.newSingleThreadExecutor()
    try {
        val source = fixture.copyTo(File(root, "input.dwg"))
        val uri = Uri.fromFile(source)
        val key = "7".repeat(64)
        val first = File(root, "$key.scene")
        val budget = ModelPackets.writer(hash).use { writer ->
            val scene = decodeFixture(context, source, first, packetWriter = writer)
            val limits = CompactEditBudget.from(scene)
            check(limits.pen == 1 && limits.clouds == 0 && !limits.dimension && limits.xyzRows == 0)
            RendererController(context.getSystemService(ActivityManager::class.java), first, null, null, verifier) { true }
                .prepare(scene, false, null, SceneDirectory(root, key), quiet = true)
            check(writer.publish()) { "Compact packet not sealed" }
            limits
        }
        check(ModelPackets.reader("0".repeat(64)) == null)
        checkNotNull(ModelPackets.reader(hash)).use { reader ->
            val scene = decodeFixture(context, source, File(root, "reuse.scene"), packetReader = reader)
            check(scene.optBoolean("modelPacketReused") && CompactEditBudget.from(scene) == budget)
            report.putBoolean("capacityReused", true)
        }
        val base = DrawingSaveRequest(source, uri, uri, source.name,
            doubleArrayOf(-1.5, 1.2, 3.0, 1.0), "Ölçü 301", 3, 0L, delete = false,
            drawing = false, batch = emptyList(), binding = DraftBinding(uri.toString(), hash, "0:0:1"),
            submitted = emptyList(), editBudget = budget)
        val commands = mapOf(
            "cloud" to base,
            "dimension" to base.copy(drawing = true, note = "${DraftTool.LINEAR.ordinal} 0 0.1 3 -1 0 1 0 0 1\n"),
            "table" to base.copy(drawing = true, note = "7 1 0.05 3 -2 2 10 20 30 40\n5 -", color = 7),
        )
        for ((name, request) in commands) {
            val result = DrawingSaveCoordinator.save(app, request).get(90, TimeUnit.SECONDS)
            check(result.target != uri && result.hash != hash && CadTextGlyphs.sha256(source) == hash)
            check(result.source.toPath().startsWith(root.toPath()) && CadTextGlyphs.sha256(result.source) == result.hash)
            val scene = decodeFixture(context, result.source, File(root, "$name.scene"))
            val skipped = scene.getJSONObject("skipped")
            report.putString(name + "Scene", "indexed=" + scene.optBoolean("blockView") +
                " skipped=" + skipped + " labels=" + scene.optInt("textOutlines"))

            val folder = File(root, name).apply { check(mkdir()) }
            result.source.copyTo(File(folder, "input.dwg"))
            val done = CompletableFuture<String?>()
            Handler(Looper.getMainLooper()).post {
                val writer = MarkupWriter(app, indexedScene =
                    scene.optBoolean("blockView") || scene.optBoolean("indexedEdit"))
                val finish: (String?) -> Unit = { done.complete(it) }
                when (name) {
                    "cloud" -> writer.list(folder, finish)
                    "dimension" -> writer.drawings(folder, finish)
                    else -> writer.coordinates(folder, finish)
                }
            }
            done.get(60, TimeUnit.SECONDS)?.let { error(it) }
            val json = File(folder, "markups.json").readText()
            when (name) {
                "cloud" -> {
                    val cloud = readMarkupCatalog(json, 0.0, 0.0, 1.0).single()
                    check(cloud.note == request.note && cloud.color == request.color &&
                        cloud.rect == request.rect.toList() && cloud.handle.toLong(16) > 0) { "Cloud mismatch: $cloud" }
                }
                "dimension" -> {
                    val command = readDraftCatalog(json, 0.0, 0.0, 1.0)
                        .single { it.command.tool == DraftTool.LINEAR }.command
                    check(command.handle > 0 && command.color == request.color &&
                        command.dimensionPoint == MeasurePoint(0.0, 1.0) &&
                        command.points == listOf(MeasurePoint(-1.0, 0.0), MeasurePoint(1.0, 0.0))) { "Dimension mismatch: $command" }
                }
                else -> {
                    val saved = DraftBinding(result.target.toString(), result.hash, "0:0:1")
                    val table = coordinateCatalog(json, saved).single()
                    val key = table.handle.toString(16).uppercase()
                    check(scene.getJSONObject("markupSlots").getInt(key) > 32768)
                    check(table.handle > 0 && table.hasZ && table.origin == MeasurePoint(-2.0, 2.0) &&
                        table.rows == listOf(MeasurePoint(10.0, 20.0, 5.0), MeasurePoint(30.0, 40.0))) { "Table mismatch: $table" }
                }
            }
            report.putLong(name, result.source.length())
            check(skipped.length() == 0 && scene.optBoolean("blockView")) { name }
        }
    } finally {
        ModelPackets.clear()
        verifier.shutdownNow()
        prefs.forEach { context.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}
