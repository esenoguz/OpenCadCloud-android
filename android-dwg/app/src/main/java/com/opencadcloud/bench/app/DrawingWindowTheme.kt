package com.opencadcloud.bench

import android.os.Build
import android.view.Window
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DrawingWindowTheme(window: Window, light: Boolean, content: @Composable () -> Unit) {
    val palette = remember(light) { appColors(light) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    @OptIn(ExperimentalLayoutApi::class)
    val gestureNavigation =
        Build.VERSION.SDK_INT >= 29 &&
            WindowInsets.navigationBarsIgnoringVisibility.getBottom(density) > 0 &&
            WindowInsets.tappableElementIgnoringVisibility.getBottom(density) == 0
    val tablet = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp >= 600
    val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(gestureNavigation, tablet, focused) {
        if (!focused) return@LaunchedEffect
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val navigation = androidx.core.view.WindowInsetsCompat.Type.navigationBars()
        if (tablet || gestureNavigation) {
            bars.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(navigation)
        } else {
            bars.show(navigation)
        }
    }
    LaunchedEffect(light) {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = palette.background.toArgb()
            window.navigationBarColor = palette.background.toArgb()
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    MaterialTheme(
        colorScheme = palette,
        shapes =
            Shapes(
                extraSmall = RoundedCornerShape(13.dp),
                small = RoundedCornerShape(13.dp),
                medium = RoundedCornerShape(17.dp),
                large = RoundedCornerShape(24.dp),
                extraLarge = RoundedCornerShape(28.dp),
            ),
        typography =
            Typography(
                bodyLarge =
                    androidx.compose.ui.text.TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                bodyMedium =
                    androidx.compose.ui.text.TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
                bodySmall =
                    androidx.compose.ui.text.TextStyle(fontSize = 11.sp, lineHeight = 16.sp),
                labelLarge =
                    androidx.compose.ui.text.TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
            ),
        content = content,
    )
}
