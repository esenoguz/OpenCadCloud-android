package com.opencadcloud.bench

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class PhotoSpot(val point: MeasurePoint, val photos: List<DrawingPhoto>)

internal fun photoModelPoint(frame: List<Double>, x: Double, y: Double): MeasurePoint? =
    MeasurePoint((x - frame[0]) / frame[2], (y - frame[1]) / frame[2])
        .takeIf { it.x.isFinite() && it.y.isFinite() }

internal fun drawingPhotoSpots(frame: String, photos: List<DrawingPhoto>): List<PhotoSpot> {
    val coordinates = frame.drawingFrame() ?: return emptyList()
    // Group in DWG coordinates, independent of screen rounding and the current zoom.
    return photos.groupBy { (it.x + 0.0) to (it.y + 0.0) }.mapNotNull { (world, group) ->
        photoModelPoint(coordinates, world.first, world.second)?.let { PhotoSpot(it, group) }
    }
}

internal data class PlacedPhoto(
    val spot: PhotoSpot,
    val tip: Offset,
    val center: Offset,
    val radius: Float,
    val thumbnail: Rect?,
) {
    val path get() = spot.photos.first().path
}

internal fun layoutDrawingPhotos(
    spots: List<PhotoSpot>, t: DrawingTransform, density: Float,
): List<PlacedPhoto> {
    val unit = density * drawingPinScale(t.zoom).coerceAtLeast(.55f)
    val previews = ArrayList<Rect>()
    val side = 44f * density
    val placed = ArrayList<PlacedPhoto>()
    for (spot in spots) {
        val p = t.screen(spot.point)
        val tip = Offset(p.x.toFloat(), p.y.toFloat())
        if (tip.x !in 0f..t.width.toFloat() || tip.y !in 0f..t.height.toFloat()) continue
        // Record pins point upwards. Prefer the other side at a shared anchor.
        val angle = spot.photos.first().angle
        val facingDown = angle != null && angle in 215.0..325.0
        val above = tip.y + 36 * unit > t.height || (facingDown && tip.y >= 36 * unit)
        val dy = if (above) -21 * unit else 21 * unit
        val center = tip + Offset(0f, dy)
        var thumbnail: Rect? = null
        if (t.zoom >= 2.5f && t.height >= side) {
            val top = (center.y - side / 2).coerceIn(0f, t.height - side)
            for (direction in 0..1) {
                val preferLeft = angle != null && (angle < 60.0 || angle > 300.0)
                val toLeft = (direction == 0) == preferLeft
                val left = if (toLeft) center.x - 19 * unit - side else center.x + 19 * unit
                if (left < 0 || left + side > t.width) continue
                val bounds = Rect(left, top, left + side, top + side)
                if (previews.any { it.overlaps(bounds) }) continue
                thumbnail = bounds
                previews.add(bounds)
                break
            }
        }
        placed.add(PlacedPhoto(spot, tip, center, 12 * unit, thumbnail))
    }
    return placed
}

internal fun hitDrawingPhoto(
    placed: List<PlacedPhoto>, tap: Offset, density: Float, loaded: Set<String>,
): PhotoSpot? {
    var nearest: PlacedPhoto? = null
    var distance = 22f * density
    var preview: PhotoSpot? = null
    for (marker in placed) {
        val d = (marker.center - tap).getDistance()
        if (d <= distance && d <= 2 * marker.radius + 2 * density) {
            nearest = marker
            distance = d
        }
        if (marker.thumbnail?.contains(tap) == true && marker.path in loaded) preview = marker.spot
    }
    // A visible marker takes precedence over the image behind it, but its touch padding does not.
    if (nearest != null && distance <= nearest.radius + 2 * density) return nearest.spot
    return preview ?: nearest?.spot
}

@Composable
internal fun BoxScope.DrawingPhotoMarkers(
    view: DrawingView,
    binding: DraftBinding,
    photos: List<DrawingPhoto>,
    interactive: Boolean,
    onOpen: (List<DrawingPhoto>) -> Unit,
) {
    val spots = remember(binding.frame, photos) { drawingPhotoSpots(binding.frame, photos) }
    if (spots.isEmpty()) return
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val placed = remember(view, spots, density) {
        derivedStateOf { layoutDrawingPhotos(spots, view.transform, density) }
    }
    val images = remember(binding) { mutableStateMapOf<String, ImageBitmap>() }
    val visible by remember(placed) {
        derivedStateOf { placed.value.filter { it.thumbnail != null }.map { it.path }.toSet() }
    }
    LaunchedEffect(visible, binding) {
        val paths = visible
        for (path in images.keys.toList()) if (path !in paths) images.remove(path)
        for (path in paths) {
            if (path in images) continue
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { readPhoto(context, path, 256).asImageBitmap() }.getOrNull()
            }
            if (bitmap != null) images[path] = bitmap
        }
    }
    val open by rememberUpdatedState(onOpen)
    if (interactive) DisposableEffect(view, placed, images) {
        val listener: (Float, Float) -> Boolean = { x, y ->
            val spot = hitDrawingPhoto(placed.value, Offset(x, y), density, images.keys)
            if (spot != null) open(spot.photos)
            spot != null
        }
        view.onPhotoTap = listener
        onDispose { if (view.onPhotoTap === listener) view.onPhotoTap = null }
    }
    val countPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
    }
    val thumbnails = images.toMap()
    Canvas(Modifier.fillMaxSize()) {
        for (marker in placed.value) {
            val angle = marker.spot.photos.first().angle ?: continue
            if (angle.isFinite()) drawPhotoCone(marker.tip, angle, 2 * marker.radius, false)
        }
        for (marker in placed.value) {
            val box = marker.thumbnail ?: continue
            val image = thumbnails[marker.path] ?: continue
            val crop = minOf(image.width, image.height)
            val side = box.width.roundToInt()
            drawRect(Color.White, box.topLeft, box.size)
            val border = (2f * density).roundToInt()
            drawImage(
                image,
                srcOffset = IntOffset((image.width - crop) / 2, (image.height - crop) / 2),
                srcSize = IntSize(crop, crop),
                dstOffset = IntOffset(box.left.roundToInt() + border, box.top.roundToInt() + border),
                dstSize = IntSize(side - 2 * border, side - 2 * border),
            )
        }
        for (marker in placed.value) drawPhotoPin(marker, countPaint)
    }
}

private fun DrawScope.drawPhotoPin(marker: PlacedPhoto, paint: Paint) {
    val ink = Color(0xff007d80)
    val r = marker.radius
    val c = marker.center
    drawLine(Color.White, c, marker.tip, .36f * r)
    drawLine(ink, c, marker.tip, .18f * r)
    drawCircle(Color.White, 1.16f * r, c)
    drawCircle(ink, r, c)
    // The camera points up at rest. DWG angles start at east and increase counterclockwise.
    val angle = marker.spot.photos.first().angle
    val rotation = if (angle != null && angle.isFinite()) (90.0 - angle).toFloat() else 0f
    rotate(rotation, pivot = c) {
        drawRoundRect(
            Color.White, c - Offset(.66f * r, .38f * r), Size(1.32f * r, .87f * r),
            CornerRadius(.13f * r),
        )
        drawRect(Color.White, c - Offset(.28f * r, .55f * r), Size(.56f * r, .22f * r))
        drawCircle(ink, .30f * r, c + Offset(0f, .04f * r))
    }
    val count = marker.spot.photos.size
    if (count > 1) {
        val badge = c - Offset(.83f * r, .83f * r)
        drawCircle(Color.White, .77f * r, badge)
        drawCircle(ink, .66f * r, badge)
        val text = count.toString()
        paint.textSize = r * minOf(.87f, 1.79f / text.length)
        drawContext.canvas.nativeCanvas.drawText(
            text, badge.x, badge.y - (paint.ascent() + paint.descent()) / 2f, paint,
        )
    }
}
