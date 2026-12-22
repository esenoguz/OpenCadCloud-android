package com.opencadcloud.bench

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import java.io.File
import org.json.JSONObject

internal fun String.drawingFrame(): List<Double>? =
    split(":")
        .map { it.toDoubleOrNull() ?: Double.NaN }
        .takeIf { it.size == 3 && it.all(Double::isFinite) && it[2] > 0 }

internal fun captureRecordCamera(
    fields: MutableMap<String, String>,
    transform: DrawingTransform,
    name: String,
) {
    fields["_drawingName"] = name
    fields.remove("_camera")
    val (x, y, scale) = fields["_frame"]?.drawingFrame() ?: return
    val camera = DrawingViewport.capture(transform, x, y, scale) ?: return
    fields["_camera"] = listOf(camera.x, camera.y, camera.unitsPerZoom).joinToString(":")
    fields["_aspect"] = (transform.width.toDouble() / transform.height).toString()
}

internal fun recordCamera(fields: Map<String, String>): JSONObject? {
    val (x, y, units) = fields["_camera"]?.drawingFrame() ?: return null
    val aspect = fields["_aspect"]?.toDoubleOrNull()?.takeIf { it in 0.01..100.0 } ?: return null
    val w = 2 * units * maxOf(1.0, aspect)
    val h = 2 * units * maxOf(1.0, 1 / aspect)
    if (minOf(w, h) < 1e-12 || maxOf(w, h, kotlin.math.abs(x), kotlin.math.abs(y)) > 1e20)
        return null
    return JSONObject().put("x", x).put("y", y).put("width", w).put("height", h)
}

internal fun cloudPinFields(item: JSONObject): Map<String, String> = buildMap {
    val pin = item.optJSONObject("pin") ?: item
    val version =
        pin.optString("versionId").takeIf { !pin.isNull("versionId") && it.isNotBlank() }
            ?: return@buildMap
    put("_version", version)
    val name = item.optString("drawingName")
    if (!name.endsWith(".dwg", true)) return@buildMap
    val x = pin.optDouble("x")
    val y = pin.optDouble("y")
    if (x !in 0.0..1.0 || y !in 0.0..1.0) return@buildMap
    put("_drawingName", name)
    put("_pageX", x.toString())
    put("_pageY", y.toString())
    pin.optJSONObject("dwgView")?.let { view ->
        val cx = view.optDouble("x")
        val cy = view.optDouble("y")
        val w = view.optDouble("width")
        val h = view.optDouble("height")
        if (cx.isFinite() && cy.isFinite() && w > 0 && h > 0 && w / h in 0.01..100.0) {
            put("_camera", listOf(cx, cy, minOf(w, h) / 2).joinToString(":"))
            put("_aspect", (w / h).toString())
        }
    }
}

internal fun worldPin(fields: Map<String, String>, mapping: JSONObject? = null): MeasurePoint? {
    val frame = fields["_frame"]?.drawingFrame()
    val x = fields["_pinX"]?.toDoubleOrNull()
    val y = fields["_pinY"]?.toDoubleOrNull()
    val point =
        if (frame != null && x != null && y != null)
            MeasurePoint(frame[0] + x * frame[2], frame[1] + y * frame[2])
        else if (mapping != null) {
            val u = fields["_pageX"]?.toDoubleOrNull() ?: return null
            val v = fields["_pageY"]?.toDoubleOrNull() ?: return null
            MeasurePoint(
                (u * mapping.optDouble("width") - mapping.optDouble("ox")) /
                    mapping.optDouble("sx"),
                (v * mapping.optDouble("height") - mapping.optDouble("oy")) /
                    mapping.optDouble("sy"),
            )
        } else return null
    return point.takeIf { it.x.isFinite() && it.y.isFinite() }
}

internal fun relatedName(record: LocalRecord): String? {
    val f = record.fields
    if (worldPin(f) == null && !f.containsKey("_pageX")) return null
    return f["_drawingName"]?.takeIf { it.isNotBlank() }
        ?: f["_drawing"]?.substringAfterLast('/')?.takeIf { it.endsWith(".dwg", true) }
        ?: if (!f["_drawing"].isNullOrEmpty()) photoLabel("Çizim.dwg", "Drawing.dwg") else null
}

internal data class PinTarget(
    val uri: String,
    val name: String,
    val point: MeasurePoint,
    val fields: Map<String, String>,
    val hash: String? = null,
    val temp: File? = null,
) {
    fun clearTemp() {
        temp?.let {
            CadTextGlyphs.sidecar(it).delete()
            it.delete()
        }
    }
}

internal fun resolvePin(
    context: Context,
    record: LocalRecord,
    client: GatewayClient?,
    current: DraftBinding?,
): PinTarget {
    val fields = record.fields
    val version = fields["_version"].orEmpty()
    val name = requireNotNull(relatedName(record))
    val sync = DrawingSync(context)
    val point =
        worldPin(fields)
            ?: run {
                require(client != null && client.accountId == record.owner && version.isNotEmpty())
                requireNotNull(worldPin(fields, client.drawingMapping(record.project, version)))
            }
    val local =
        fields["_drawing"]?.takeIf { it.isNotBlank() }
            ?: current?.uri?.takeIf {
                version.isNotEmpty() &&
                    sync.recordBinding(Uri.parse(it), current.revision)["_version"] == version
            }
    if (local != null) {
        val uri = Uri.parse(local)
        val same = current?.uri == local
        val linked =
            if (version.isBlank()) true
            else
                sync
                    .recordBinding(uri, if (same) current?.revision else fields["_sourceHash"])
                    .let { it["_project"] == record.project && it["_version"] == version }
        if (
            linked &&
                (same ||
                    runCatching {
                            context.contentResolver.openInputStream(uri)?.use { true } == true
                        }
                        .getOrDefault(false))
        )
            return PinTarget(local, name, point, fields)
    }
    check(client != null && client.accountId == record.owner && version.isNotBlank()) {
        photoLabel("İlgili çizime erişilemiyor.", "Drawing unavailable.")
    }
    val file = File.createTempFile("pin-", ".dwg", context.cacheDir)
    try {
        client.download(record.project, CloudDrawing("", version, name, 0L), file) {}
        return PinTarget(
            Uri.fromFile(file).toString(),
            name,
            point,
            fields,
            CadTextGlyphs.sha256(file),
            file,
        )
    } catch (e: Exception) {
        file.delete()
        CadTextGlyphs.sidecar(file).delete()
        throw e
    }
}

internal data class PinPose(val point: MeasurePoint, val center: MeasurePoint, val zoom: Float)

internal fun pinPose(target: PinTarget, frame: String, t: DrawingTransform): PinPose? {
    val (x, y, s) = frame.drawingFrame() ?: return null
    val point = MeasurePoint((target.point.x - x) / s, (target.point.y - y) / s)
    val saved =
        target.fields["_camera"]?.drawingFrame()?.let { (a, b, c) ->
            DrawingViewport(a, b, c).restore(x, y, s)
        }
    if (saved == null) return PinPose(point, point, 4f)
    val aspect =
        target.fields["_aspect"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 1.0
    val now = t.width.toDouble() / t.height
    val fit =
        minOf(maxOf(now, 1.0) / maxOf(aspect, 1.0), maxOf(1 / now, 1.0) / maxOf(1 / aspect, 1.0))
    return PinPose(point, MeasurePoint(saved.first, saved.second), (saved.third * fit).toFloat())
}

internal data class DrawingPin(val key: String, val point: MeasurePoint, val task: Boolean, val record: LocalRecord, val world: MeasurePoint)

internal fun visibleDrawingPins(
    binding: DraftBinding,
    link: Map<String, String>,
    local: List<LocalRecord>,
    remote: List<LocalRecord>,
    mapping: JSONObject?,
    fetched: Set<String>,
): List<DrawingPin> {
    val (x, y, s) = binding.frame.drawingFrame() ?: return emptyList()
    val version = link["_version"].orEmpty()
    val relevant =
        local.filter { row ->
            val fields = row.fields
            row.kind != "Not" &&
                (if (!fields["_version"].isNullOrBlank())
                    fields["_version"] == version && row.project == link["_project"]
                else fields["_drawing"] == binding.uri || fields["_sourceHash"] == binding.revision)
        }
    val keys = remote.map { it.kind to it.remote }.toSet()
    return (relevant.filter {
            it.phase != "synced" ||
                it.kind !in fetched ||
                it.fields["_version"].isNullOrBlank() ||
                (it.kind to it.remote) in keys
        } + remote)
        .mapNotNull { row ->
            val p = worldPin(row.fields, mapping) ?: return@mapNotNull null
            DrawingPin(
                row.kind + ":" + row.remote.ifBlank { row.id },
                MeasurePoint((p.x - x) / s, (p.y - y) / s),
                row.kind == "Görev", row, p,
            )
        }
        .distinctBy { it.key }
}

@Composable
internal fun DrawingMarkers(
    view: DrawingView,
    binding: DraftBinding,
    link: Map<String, String>,
    client: GatewayClient,
    rows: List<LocalRecord>,
    selected: LocalRecord?,
    enabled: Boolean,
    onSelect: (DrawingPin) -> Unit,
) {
    val owner = client.accountId
    var remote by remember(binding, link, owner) { mutableStateOf(emptyList<LocalRecord>()) }
    var mapping by remember(binding, link, owner) { mutableStateOf<JSONObject?>(null) }
    var fetched by remember(binding, link, owner) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(binding, link, client, owner) {
        val project = link["_project"] ?: return@LaunchedEffect
        val version = link["_version"]?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        if (link["_owner"] != owner) return@LaunchedEffect
        val io = kotlinx.coroutines.Dispatchers.IO
        // No drawing download. Only read pins visible to this account and drawing version.
        val records = mutableListOf<LocalRecord>()
        for (kind in listOf("Issue", "Görev")) {
            val result =
                kotlinx.coroutines.withContext(io) {
                    runCatching { client.listRecords(kind, project, version) }.getOrNull()
                } ?: continue
            if (owner != client.accountId) return@LaunchedEffect
            if (result.isNotEmpty() && mapping == null)
                mapping =
                    kotlinx.coroutines.withContext(io) {
                        runCatching { client.drawingMapping(project, version) }.getOrNull()
                    } ?: continue
            records.addAll(result)
            remote = records.toList()
            fetched = fetched + kind
        }
    }
    val pins =
        remember(rows, remote, binding, link, mapping, fetched, owner) {
            visibleDrawingPins(
                binding,
                link,
                rows.filter { it.owner == owner },
                remote,
                mapping,
                fetched,
            )
        }
    if (pins.isEmpty()) return
    val active = selected?.let { it.kind + ":" + it.remote.ifBlank { it.id } }
    val choose by rememberUpdatedState(onSelect)
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    // Keep each leader tip on the original DWG point. Share the displaced
    // screen positions between rendering and hit testing.
    fun positions(t: DrawingTransform): List<Pair<DrawingPin, Offset>> {
        val result = ArrayList<Pair<DrawingPin, Offset>>()
        val spacing = 26f * density
        for (pin in pins) {
            if (pin.key == active) continue
            val p = t.screen(pin.point)
            val x = p.x.toFloat()
            val y = p.y.toFloat() - 18f * density
            if (x !in -spacing..t.width + spacing || y !in -spacing..t.height + spacing) continue
            var center = Offset(x, y)
            var step = 0
            while (result.any { (it.second - center).getDistanceSquared() < spacing * spacing }) {
                step++
                if (step > t.width / spacing * 2) break
                val delta = ((step + 1) / 2) * spacing * (if (step % 2 == 1) 1 else -1)
                if (x + delta in 0f..t.width.toFloat()) center = Offset(x + delta, y)
            }
            result.add(pin to center)
        }
        return result
    }
    if (enabled) DisposableEffect(view, pins, density, active) {
        view.onPinTap = { x, y ->
            val t = view.transform
            var distance = 22f * density
            var hit: DrawingPin? = null
            for ((pin, center) in positions(t)) {
                val d = kotlin.math.hypot(center.x - x, center.y - y)
                if (d <= distance) {
                    hit = pin
                    distance = d
                }
            }
            hit?.let(choose)
        }
        onDispose { view.onPinTap = null }
    }
    Canvas(Modifier.fillMaxSize()) {
        val t = view.transform
        val r = 10.dp.toPx()
        val stroke = 2.dp.toPx()
        for ((pin, center) in positions(t)) {
            val p = t.screen(pin.point)
            val tip = Offset(p.x.toFloat(), p.y.toFloat())
            if (tip.x !in -r..size.width + r || tip.y !in 0f..size.height + 3 * r) continue
            val ink = if (pin.task) Color(0xff058464) else Color(0xffde472d)
            drawLine(Color.White, center, tip, stroke * 2)
            drawLine(ink, center, tip, stroke)
            drawCircle(Color.White, r + stroke, center)
            drawCircle(ink, r, center)
            if (pin.task) {
                val joint = center + Offset(-.13f * r, .35f * r)
                drawLine(Color.White, center + Offset(-.53f * r, -.03f * r), joint, stroke)
                drawLine(Color.White, joint, center + Offset(.55f * r, -.42f * r), stroke)
            } else {
                drawLine(
                    Color.White,
                    center - Offset(0f, .52f * r),
                    center + Offset(0f, .12f * r),
                    stroke,
                )
                drawCircle(Color.White, stroke * .62f, center + Offset(0f, .46f * r))
            }
        }
    }
}

@Composable
internal fun BoxScope.RecordMarker(view: DrawingView, point: MeasurePoint, dismiss: () -> Unit) {
    Canvas(Modifier.fillMaxSize()) {
        val pos = view.transform.screen(point)
        val tip = Offset(pos.x.toFloat(), pos.y.toFloat())
        val r = 13.dp.toPx()
        val center = tip - Offset(0f, 2 * r)
        fun marker(color: Color, radius: Float) {
            drawCircle(color, radius, center)
            drawPath(
                Path().apply {
                    moveTo(center.x - radius * .90f, center.y + radius * .43f)
                    lineTo(tip.x, tip.y)
                    lineTo(center.x + radius * .90f, center.y + radius * .43f)
                    close()
                },
                color,
            )
        }
        marker(Color.White, r + 2.dp.toPx())
        marker(Color(0xffe04436), r)
        drawCircle(Color.White, 5.dp.toPx(), center)
    }
    FilledTonalIconButton(
        onClick = dismiss,
        modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
    ) {
        Glyph("close")
    }
}
