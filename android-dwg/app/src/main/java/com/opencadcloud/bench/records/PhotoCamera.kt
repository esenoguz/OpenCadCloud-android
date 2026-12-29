package com.opencadcloud.bench

import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PhotoCamera(
    count: Int,
    limit: Int,
    onShot: (String, String) -> Unit,
    onEdit: (String) -> Unit,
    close: () -> Unit,
    temporary: Boolean = false,
) {
    val context = LocalContext.current
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val camera =
        remember(context) {
            LifecycleCameraController(context).apply {
                setEnabledUseCases(androidx.camera.view.CameraController.IMAGE_CAPTURE)
            }
        }
    val shots = remember { mutableStateListOf<String>() }
    var busy by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val main = ContextCompat.getMainExecutor(context)
    val currentShot by rememberUpdatedState(onShot)
    val valid = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(camera, life) {
        valid.set(true)
        runCatching {
                camera.bindToLifecycle(life)
                val init = camera.initializationFuture
                init.addListener(
                    {
                        ready = runCatching { init.get() }.isSuccess
                        error = !ready
                    },
                    main,
                )
            }
            .onFailure { error = true }
        onDispose {
            valid.set(false)
            camera.unbind()
        }
    }
    Dialog({ if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(Color(0xff10151c)).safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        controller = camera
                    }
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            if (error)
                Text(ui("Kamera açılamadı. Cihazdan dosya seçebilirsiniz."), color = Color.White)
            if (shots.isNotEmpty())
                Text(
                    ui("Düzenlemek için fotoğrafa dokunun"),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xffb3c4cf),
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shots, key = { it }) { uri ->
                    val image by
                        produceState<android.graphics.Bitmap?>(null, uri) {
                            value =
                                withContext(Dispatchers.IO) {
                                    runCatching { readPhoto(context, uri, 240) }.getOrNull()
                                }
                        }
                    Box(
                        Modifier.size(68.dp).clip(RoundedCornerShape(12.dp)).clickable(
                            enabled = !busy
                        ) {
                            onEdit(uri)
                        }
                    ) {
                        image?.let {
                            Image(
                                it.asImageBitmap(),
                                ui("Düzenle"),
                                Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                Text(
                    "$count / $limit",
                    color = Color.White,
                    modifier = Modifier.width(80.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                val label = ui("Fotoğraf çek")
                val enabled = ready && !busy && count < limit
                Box(
                    Modifier.size(74.dp)
                        .semantics { contentDescription = label }
                        .border(3.dp, if (enabled) Color.White else Color.Gray, CircleShape)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(if (enabled) Color.White else Color.DarkGray)
                        .clickable(enabled = enabled) {
                            busy = true
                            error = false
                            runCatching {
                                    val file = photoFile(context, temporary)
                                    try {
                                        camera.takePicture(
                                            ImageCapture.OutputFileOptions.Builder(file).build(),
                                            main,
                                            object : ImageCapture.OnImageSavedCallback {
                                                override fun onImageSaved(
                                                    result: ImageCapture.OutputFileResults
                                                ) {
                                                    busy = false
                                                    if (!valid.get() || file.length() == 0L) {
                                                        file.delete()
                                                        error = true
                                                        return
                                                    }
                                                    val uri = if (temporary) file.absolutePath else photoUri(context, file)
                                                    currentShot(file.name, uri)
                                                    shots.add(0, uri)
                                                }

                                                override fun onError(
                                                    exception: ImageCaptureException
                                                ) {
                                                    file.delete()
                                                    busy = false
                                                    error = true
                                                }
                                            },
                                        )
                                    } catch (e: Exception) {
                                        file.delete()
                                        throw e
                                    }
                                }
                                .onFailure {
                                    busy = false
                                    error = true
                                }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy)
                        CircularProgressIndicator(Modifier.size(30.dp), color = Color(0xff66e1d0))
                }
                TextButton(close, modifier = Modifier.width(80.dp), enabled = !busy) {
                    Text(ui("Bitti"), color = Color(0xff66e1d0))
                }
            }
        }
    }
}
