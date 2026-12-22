package com.opencadcloud.bench

import android.text.format.DateFormat
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val copyId = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}-")
internal fun drawingTimeFormat(locale: Locale, zone: ZoneId, order: CharArray, fullDay: Boolean): DateTimeFormatter {
    val date = order.joinToString("-") {
        when (it) {
            'M' -> "MM"
            'd' -> "dd"
            else -> "yyyy"
        }
    }
    val clock = if (fullDay) "HH-mm" else "hh-mm a"
    return DateTimeFormatter.ofPattern("${clock}_$date", locale).withZone(zone)
}

@Composable
internal fun rememberDrawingTimeFormat(): DateTimeFormatter {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun current() = drawingTimeFormat(locale, ZoneId.systemDefault(),
        DateFormat.getDateFormatOrder(context), DateFormat.is24HourFormat(context))
    var formatter by remember(context, locale) { mutableStateOf(current()) }
    LifecycleResumeEffect(context, locale) {
        formatter = current()
        onPauseOrDispose {}
    }
    return formatter
}

// Keep the storage key intact for shortcuts, source tracking and cloud sync.
internal fun File.drawingDisplayName(formatter: DateTimeFormatter): String {
    val raw = name
    if (!raw.endsWith(".dwg", true) || !copyId.containsMatchIn(raw)) return raw
    val time = lastModified()
    val original = raw.replaceFirst(copyId, "")
    if (time <= 0) return original
    return original.dropLast(4) + " - " + formatter.format(Instant.ofEpochMilli(time)) + original.takeLast(4)
}
