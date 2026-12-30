package com.opencadcloud.bench

import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color

internal const val DARK_BACKGROUND_ARGB = 0xff2a343e.toInt()

internal fun appColors(light: Boolean): ColorScheme =
    if (light)
        lightColorScheme(
            primary = Color(0xff2563b5),
            onPrimary = Color.White,
            secondary = Color(0xff2563b5),
            primaryContainer = Color(0xffdae8fa),
            onPrimaryContainer = Color(0xff193c69),
            secondaryContainer = Color(0xffe1eaf6),
            onSecondaryContainer = Color(0xff203b5e),
            background = Color(0xfff3f6fa),
            onBackground = Color(0xff202c3c),
            surface = Color(0xfff8faff),
            onSurface = Color(0xff202c3c),
            surfaceVariant = Color(0xffe4ebf4),
            onSurfaceVariant = Color(0xff596879),
            outline = Color(0xffb6c5d8),
        )
    else
        darkColorScheme(
            primary = Color(0xffa3c9ff),
            onPrimary = Color(0xff102643),
            secondary = Color(0xffa3c9ff),
            primaryContainer = Color(0xff293e58),
            onPrimaryContainer = Color(0xffe9f0f8),
            secondaryContainer = Color(0xff293e58),
            onSecondaryContainer = Color(0xffe9f0f8),
            surface = Color(0xff182434),
            onSurface = Color(0xffe9f0f8),
            surfaceVariant = Color(0xff203147),
            onSurfaceVariant = Color(0xffa2aebf),
            outline = Color(0xff344456),
            background = Color(DARK_BACKGROUND_ARGB),
            onBackground = Color(0xffe9f0f8),
        )
