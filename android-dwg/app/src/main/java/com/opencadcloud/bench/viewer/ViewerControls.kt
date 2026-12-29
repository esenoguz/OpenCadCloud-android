package com.opencadcloud.bench

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import com.opencadcloud.bench.session.DocumentTabs

internal class ViewerControls(
    val quietReload: Boolean,
    val switchingTab: Boolean,
    val viewerRequest: Int,
    val tabs: DocumentTabs,
    val onSelectTab: (String) -> Unit,
    val onCloseTab: (String) -> Unit,
    val modelScale: Double,
    val modelFrame: String,
    val unitCode: Int,
    val createView: () -> DrawingView,
)

@Composable
internal fun ViewerSurface(
    controls: ViewerControls,
    onCreated: (DrawingView) -> Unit,
    collapseTabs: () -> Unit,
) {
    // A gesture handler can outlive the tab strip it originally observed.
    val onTouch by rememberUpdatedState(collapseTabs)
    AndroidView(
        factory = { controls.createView().also(onCreated) },
        modifier = Modifier.fillMaxSize().pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                onTouch()
            }
        },
    )
}
