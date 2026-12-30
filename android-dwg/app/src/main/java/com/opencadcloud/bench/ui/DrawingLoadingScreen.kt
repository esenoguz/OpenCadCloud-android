package com.opencadcloud.bench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Stays above navigation until the final scene has reached the renderer. */
@Composable
internal fun DrawingLoadingScreen(
    filename: String, stage: String, downloadBytes: AtomicLong?, onCancelDownload: () -> Unit,
) {
    BackHandler { if (downloadBytes != null) onCancelDownload() }
    Box(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = .94f))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Glass(Modifier.padding(24.dp).widthIn(max = 360.dp).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Spacer(Modifier.height(8.dp))
                Text(ui("Çizim açılıyor"), fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(
                    filename,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                if (downloadBytes != null) {
                    DownloadSpeed(stage, downloadBytes)
                } else {
                    Text(
                        uiMessage(stage),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
}

internal fun megabytesPerSecond(bytes: Long, elapsedNanos: Long): Double =
    if (elapsedNanos > 0) bytes.coerceAtLeast(0) * 1000.0 / elapsedNanos else 0.0

@Composable
private fun DownloadSpeed(stage: String, bytes: AtomicLong) {
    // Sample only the small label. A stalled connection falls back to zero.
    val rate = produceState(0.0, bytes) {
        var previous = bytes.get()
        var time = System.nanoTime()
        while (true) {
            delay(500)
            val now = System.nanoTime()
            val total = bytes.get()
            value = megabytesPerSecond(total - previous, now - time)
            time = now
            previous = total
        }
    }
    val speed = String.format(Locale.forLanguageTag(AppLanguage.code), "%.2f", rate.value)
    val detail = ui("({{p0}} MB/sn)", speed)
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        buildAnnotatedString {
            append(stage)
            append(' ')
            withStyle(SpanStyle(color = secondary)) { append(detail) }
        },
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}
