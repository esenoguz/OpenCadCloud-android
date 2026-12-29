package com.opencadcloud.bench

import android.app.Instrumentation
import android.graphics.*
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Compare the live mask with actual DWG fill triangles on a synthetic, known fixture. */
internal class MTextLanguageCheck(private val runner: Instrumentation, mode: String) {
    private val samples = listOf(
        "tr" to "Ölçü ıİ şğüç",
        "en" to "Floor plan",
        "zh-CN" to "建筑平面图",
        "es" to "Diseño de área",
        "hi" to "भवन की योजना",
        "ar" to "مخطط الطابق",
        "fr" to "Étage supérieur",
        "bn" to "ভবনের নকশা",
        "pt" to "Planta do edifício",
        "ru" to "План этажа",
        "ur" to "عمارت کا نقشہ",
        "id" to "Denah lantai",
        "de" to "Gebäudegröße",
        "ja" to "建物の平面図",
        "mr" to "इमारतीचा नकाशा",
        "te" to "భవనం నమూనా",
        "ta" to "கட்டிட வரைபடம்",
        "vi" to "Bản vẽ tầng",
        "ko" to "건물 평면도",
        "fa" to "نقشه ساختمان",
        "sw" to "Mpango wa jengo",
        "it" to "Pianta dell’edificio",
        "pa" to "ਇਮਾਰਤ ਦਾ ਨਕਸ਼ਾ",
        "kn" to "ಕಟ್ಟಡದ ನಕ್ಷೆ",
        "gu" to "મકાનનો નકશો",
        "th" to "แผนผังอาคาร",
        "pl" to "Rzut piętra",
        "uk" to "План поверху",
        "nl" to "Plattegrond",
        "ms" to "Pelan lantai",
        "zh-TW" to "建築平面圖",
        "cs" to "Půdorys podlaží",
        "hu" to "Épület földszint",
        "ro" to "Schiță clădire",
        "az" to "Ölçü və mərtəbə",
        "pt-BR" to "Planta do térreo",
        "he" to "תוכנית קומה",
        "emoji" to "Test 🙂",
    )
    private val width = 600
    private val height = 200
    private val pitch = 400
    private val drafts = samples.mapIndexed { index, (_, text) ->
        val y = 1000.0 + index * pitch
        val note = when (mode) {
            "lines" -> "$text\nA-123"
            "wrap" -> "A-12 $text 2345 $text + 10.5 m"
            else -> error("Use -e mtextLanguages lines or -e mtextLanguages wrap")
        }
        MarkupDraft(MeasurePoint(1000.0, y), MeasurePoint(1000.0 + width, y + height),
            note, 6, mtext = true)
    }

    fun run(): String {
        val target = runner.targetContext
        val folder = File(target.noBackupFilesDir, "markup-jobs/" + UUID.randomUUID())
        check(folder.mkdirs())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val input = File(folder, "input.dwg")
            runner.context.assets.open("writer-checks/AC1027.dwg").use { src ->
                input.outputStream().use { src.copyTo(it) }
            }
            check(CadTextGlyphs.sha256(input).equals(
                "28bc10b7a640880a77ce4db9a59626e70a3c2614d90b175659389acc8eb515a0", true))
            val writes = drafts.flatMap { it.drawingWrites(0.0, 0.0, 1.0) }
            val packet = checkNotNull(MarkupBatchPacket.encode("AC1027", true, writes))
            val result = CompletableFuture<String?>()
            runner.runOnMainSync {
                MarkupWriter(target).batch(folder, writes, true, packet, executor,
                    allowSerialFallback = false, done = { result.complete(it) })
            }
            val error = result.get(120, TimeUnit.SECONDS)
            check(error == null) { error.orEmpty() }
            val output = File(folder, "output.dwg")
            val scene = File(folder, "languages.scene")
            NativeText.initialize(target.assets, output)
            val report = JSONObject(NativeEngine.decode(output.path, scene.path, 256L shl 20, 0, false))
            val saved = render(RenderScene.read(File(scene.path + ".tiles"), 256L shl 20), report)
            val preview = MarkupPacket(target.assets)
            val sheet = Bitmap.createBitmap(width * 2, height * samples.size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.WHITE)
            val summary = StringBuilder("language,overlap_percent,edge_delta_px\n")
            for ((index, sample) in samples.withIndex()) {
                val mask = checkNotNull(preview.encode(listOf(drafts[index]), 2f))
                val live = liveImage(mask)
                val actual = saved[index]
                canvas.drawBitmap(live, 0f, (index * height).toFloat(), null)
                canvas.drawBitmap(actual, width.toFloat(), (index * height).toFloat(), null)
                summary.append(sample.first).append(',').append(compare(live, actual)).append('\n')
                live.recycle()
                actual.recycle()
            }
            val evidence = File.createTempFile("mtext-check-", ".png", checkNotNull(target.externalCacheDir))
            evidence.outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return summary.append("image=").append(evidence.path).toString()
        } finally {
            executor.shutdownNow()
            folder.deleteRecursively()
        }
    }

    private fun image() = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    private fun liveImage(packet: ByteArray): Bitmap {
        val bytes = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        bytes.position(36)
        val w = bytes.int
        val h = bytes.int
        val offset = bytes.int
        val dx = bytes.float / 2
        val dy = bytes.float / 2
        val alpha = IntArray(w * h) { packet[offset + it].toInt() shl 24 }
        val mask = Bitmap.createBitmap(alpha, w, h, Bitmap.Config.ARGB_8888)
        val destination = RectF(width / 2 - dx, height / 2 - dy, width / 2 + dx, height / 2 + dy)
        return image().also {
            Canvas(it).drawBitmap(mask, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
            mask.recycle()
        }
    }

    private fun render(scene: RenderScene, report: JSONObject): List<Bitmap> {
        val scale = report.getDouble("modelScale")
        val originX = report.getDouble("modelOriginX") - 1000
        val originY = report.getDouble("modelOriginY") - 1000
        val images = samples.map { image() }
        val canvases = images.map { Canvas(it) }
        val path = Path()
        val paint = Paint()
        fun draw(buffer: ByteBuffer, matrix: FloatArray, first: Int, count: Int) {
            for (vertex in first until first + count step 3) {
                path.rewind()
                var index = 0
                for (corner in 0..2) {
                    val at = (vertex + corner) * scene.stride
                    val x = buffer.getFloat(at)
                    val y = buffer.getFloat(at + 4)
                    val u = originX + scale * (x * matrix[0] + y * matrix[3] + matrix[6])
                    val v = originY + scale * (x * matrix[1] + y * matrix[4] + matrix[7])
                    if (corner == 0) index = ((v - height / 2) / pitch).roundToInt()
                    val screenY = (height + pitch * index - v).toFloat()
                    if (corner == 0) path.moveTo(u.toFloat(), screenY) else path.lineTo(u.toFloat(), screenY)
                }
                path.close()
                canvases.getOrNull(index)?.drawPath(path, paint)
            }
        }
        for ((instance, tile) in scene.fillCommands) {
            if (instance < 0) draw(checkNotNull(scene.fills), scene.rootMatrix, tile.first, tile.count)
            else {
                val placement = scene.blocks.placements[instance]
                val mesh = scene.blocks.fillMeshes[placement.mesh]
                draw(mesh, placement.matrix, 0, mesh.limit() / scene.stride)
            }
        }
        return images
    }

    private fun compare(a: Bitmap, b: Bitmap): String {
        val bounds = arrayOf(Rect(), Rect())
        val pixels = arrayOf(a, b).map { image ->
            IntArray(width * height).also { image.getPixels(it, 0, width, 0, 0, width, height) }
        }
        var union = 0
        var common = 0
        for (i in pixels.first().indices) {
            val left = pixels[0][i] < 0
            val right = pixels[1][i] < 0
            val x = i % width
            val y = i / width
            if (left) bounds[0].union(x, y, x + 1, y + 1)
            if (right) bounds[1].union(x, y, x + 1, y + 1)
            if (left || right) union++
            if (left && right) common++
        }
        val delta = listOf(bounds[0].left - bounds[1].left, bounds[0].right - bounds[1].right,
            bounds[0].top - bounds[1].top, bounds[0].bottom - bounds[1].bottom).maxOf { kotlin.math.abs(it) }
        check(!bounds[0].isEmpty) { "Missing preview mask" }
        return "${common * 100 / union},$delta"
    }
}
