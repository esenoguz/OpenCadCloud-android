package com.opencadcloud.bench

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun drawingPhotoPoint(t: DrawingTransform, frame: String, x: Float, y: Float): MeasurePoint? {
    val f = frame.drawingFrame() ?: return null
    val p = t.model(x, y)
    return MeasurePoint(f[0] + p.x * f[2], f[1] + p.y * f[2])
        .takeIf { it.x.isFinite() && it.y.isFinite() }
}

@Composable
internal fun BoxScope.DrawingPhotos(
    view: DrawingView, binding: DraftBinding, account: String,
    client: GatewayClient?, projects: List<CloudProject>, project: String?,
    placing: Boolean, visible: Boolean, close: () -> Unit, finish: () -> Unit,
    showPins: Boolean = true,
    pinsInteractive: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(account, binding.uri) {
        DrawingPhotoStore(context.applicationContext, account, binding.uri)
    }
    val lock = remember(store) { Mutex() }
    var photos by remember(store) { mutableStateOf(emptyList<DrawingPhoto>()) }
    var point by remember { mutableStateOf<MeasurePoint?>(null) }
    var direction by remember { mutableStateOf<MeasurePoint?>(null) }
    var angle by remember { mutableStateOf<Double?>(null) }
    var gallery by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<DrawingPhoto?>(null) }
    var sharing by remember { mutableStateOf(emptyList<DrawingPhoto>()) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableIntStateOf(0) }
    val shots = remember { mutableStateMapOf<String, DrawingPhoto>() }

    var edits by remember(store) { mutableIntStateOf(0) }
    var status by remember(store) { mutableStateOf<String?>(null) }
    val epoch by photoChanges.collectAsState()
    fun update(change: () -> Unit) {
        pending++
        scope.launch {
            try {
                lock.withLock {
                    photos = withContext(Dispatchers.IO) {
                        try {
                            change()
                        } catch (e: Exception) {
                            // A later picker entry can fail after earlier entries were published.
                            withContext(Dispatchers.Main) { error = true }
                        }
                        if (client != null && store.hasPending()) {
                            DrawingSync.schedule(context.applicationContext, photos = true)
                        }
                        store.list()
                    }
                    edits++
                    status = null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
            } finally {
                pending--
            }
        }
    }
    LaunchedEffect(store, client, edits, epoch, project) {
        val running = coroutineContext.job
        val app = context.applicationContext
        suspend fun refresh() = lock.withLock {
            photos = withContext(Dispatchers.IO) { store.list() }
        }
        while (isActive) {
            var wait = 45000L
            try {
                refresh()
                val active = client ?: break
                status = withContext(Dispatchers.IO) {
                    val link = DrawingSync(app).markupLink(binding.uri, active.accountId)
                    when {
                        link == null -> {
                            wait = 8000L
                            null
                        }
                        !SyncNetworkPolicy.allows(app) -> {
                            wait = 3000L
                            if (store.hasPending()) "Fotoğraf eşitleme bekliyor" else null
                        }
                        syncPhotoLink(app, active, binding.uri, store, link) { running.isActive } ->
                            "Fotoğraflar eşitlendi"
                        else -> {
                            wait = 10000L
                            "Fotoğraf eşitleme bekliyor"
                        }
                    }
                }
                refresh()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "Fotoğraflar eşitlenemedi"
                wait = 15000L
            }
            delay(wait)
        }
    }
    fun add(values: List<String>) {
        val at = point ?: return
        if (values.isEmpty()) return
        val heading = photos.firstOrNull { it.x == at.x && it.y == at.y }?.angle ?: angle
        gallery = true
        update {
            for (value in values) {
                val saved = store.add(at.x, at.y, value, heading)
                if (value.startsWith("/")) {
                    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { shots[value] = saved }
                }
            }
        }
    }
    // Only camera captures use private temporary paths. Picker results are content URIs.
    LaunchedEffect(camera, pending) {
        if (!camera && pending == 0) {
            shots.keys.toList().forEach { java.io.File(it).delete() }
            shots.clear()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        add(it.filter { uri -> uri.scheme == "content" }.map { uri -> uri.toString() })
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) camera = true else error = true
    }
    if (!visible) return
    if (showPins && photos.isNotEmpty()) {
        DrawingPhotoMarkers(view, binding, photos, pinsInteractive) { selected ->
            val first = selected.first()
            point = MeasurePoint(first.x, first.y)
            angle = first.angle
            gallery = true
        }
    }
    if (placing) {
        val anchor = direction
        if (anchor != null) {
            PhotoDirection(view, binding, anchor, onCancel = { direction = null }) { degrees ->
                point = anchor
                angle = degrees
                direction = null
                choosing = true
            }
            return
        }
        Box(Modifier.fillMaxSize().pointerInput(view, binding, showPins) {
            detectTapGestures {
                if (showPins && view.onPhotoTap?.invoke(it.x, it.y) == true) return@detectTapGestures
                direction = drawingPhotoPoint(view.transform, binding.frame, it.x, it.y)
                if (direction == null) error = true
            }
        })
        val layout = LocalAppLayout.current
        Glass(Modifier.align(Alignment.BottomCenter).widthIn(max = layout.dockWidth)
            .padding(horizontal = layout.edge, vertical = layout.dockBottom).fillMaxWidth()) {
            AdaptiveDockRow(2) {
                DockButton("back", ui("Geri"), enabled = pending == 0, action = close)
                DockButton("menu", ui("Fotoğraflar") + " (${photos.size})") {
                    point = null
                    gallery = true
                }
            }
        }
    }
    if (camera) {
        PhotoCamera(shots.size + pending, 100, { _, uri -> add(listOf(uri)) }, { uri ->
            shots[uri]?.let { camera = false; editing = it }
        }, { camera = false }, temporary = true)
        return
    }
    if (choosing) {
        PhotoSourceDialog(
            dismiss = { choosing = false },
            capture = {
                choosing = false
                shots.clear()
                permission.launch(Manifest.permission.CAMERA)
            },
            pick = {
                choosing = false
                picker.launch(arrayOf("image/*"))
            },
        )
        return
    }
    if (error) {
        AlertDialog(onDismissRequest = { error = false },
            text = { Text(ui("Fotoğraf işlenemedi")) },
            confirmButton = { TextButton({ error = false }) { Text(ui("Tamam")) } })
        return
    }
    val photo = editing
    if (photo != null) {
        PhotoViewer(photo.path, { editing = null },
            replace = { uri -> update {
                try { store.replace(photo.id, uri) } finally { java.io.File(uri).delete() }
            } },
            remove = { update { store.remove(photo.id) } }, temporary = true)
        return
    }
    if (sharing.isNotEmpty()) {
        DrawingPhotoShare(client, projects, project, sharing) { sharing = emptyList() }
        return
    }
    if (!gallery) return
    val at = point
    val shown = photos.filter { at == null || (it.x == at.x && it.y == at.y) }
    fun dismiss() {
        if (pending != 0) return
        gallery = false
        point = null
        if (placing) finish()
    }
    DrawingPhotoList(shown, pending != 0, at != null, ::dismiss, status,
        showAll = { point = null }, add = { choosing = true },
        edit = { editing = it }, share = { sharing = it },
        remove = { item -> update { store.remove(item.id) } },
        locate = { target ->
            val frame = binding.frame.drawingFrame()
            if (frame != null) {
                val center = MeasurePoint((target.x - frame[0]) / frame[2], (target.y - frame[1]) / frame[2])
                val t = view.transform
                view.markupCamera(center, t.width / 2f, t.height / 2f,
                    maxOf(t.zoom, 3f) * minOf(t.width, t.height) / 2f)
                view.releaseMarkupCamera()
                dismiss()
            }
        })
}
