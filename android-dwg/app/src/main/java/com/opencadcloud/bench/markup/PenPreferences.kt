package com.opencadcloud.bench

import android.content.Context
import androidx.compose.runtime.*

// Screen-space diameters. The original eraser had a radius of 12 dp.
internal val eraserDiameters = listOf(6, 12, 18, 24, 32, 44)
private const val DefaultEraserDiameter = 24

internal class PenPreferences(context: Context) {
    private val store = context.getSharedPreferences("drawing-pen", Context.MODE_PRIVATE)

    var color by mutableIntStateOf(store.getInt("color", 1).takeIf { it in markupPalette } ?: 1)
        private set
    var width by mutableIntStateOf(store.getInt("width", 30).takeIf { it in penWidths } ?: 30)
        private set
    var penOnly by mutableStateOf(store.getBoolean("penOnly", false))
        private set
    var pressureEnabled by mutableStateOf(store.getBoolean("pressureEnabled", true))
        private set

    fun togglePressure() {
        pressureEnabled = !pressureEnabled
        store.edit().putBoolean("pressureEnabled", pressureEnabled).apply()
    }

    var eraserDiameter by mutableIntStateOf(
        store.getInt("eraserDiameter", DefaultEraserDiameter)
            .takeIf { it in eraserDiameters } ?: DefaultEraserDiameter
    )
        private set

    fun selectEraserDiameter(value: Int) {
        if (value == eraserDiameter || value !in eraserDiameters) return
        eraserDiameter = value
        store.edit().putInt("eraserDiameter", value).apply()
    }

    fun togglePenOnly() {
        penOnly = !penOnly
        store.edit().putBoolean("penOnly", penOnly).apply()
    }

    fun selectColor(value: Int) {
        if (value == color || value !in markupPalette) return
        color = value
        store.edit().putInt("color", value).apply()
    }

    fun selectWidth(value: Int) {
        if (value == width || value !in penWidths) return
        width = value
        store.edit().putInt("width", value).apply()
    }
}
