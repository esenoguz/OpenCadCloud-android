package com.opencadcloud.bench

import androidx.compose.foundation.focusable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*

/** Bubble phase: focused text fields keep their native editing shortcuts. */
internal fun Modifier.drawingKeyboard(undo: () -> Boolean): Modifier = composed {
    val focus = remember { FocusRequester() }
    val currentUndo by rememberUpdatedState(undo)
    LaunchedEffect(Unit) { focus.requestFocus() }
    onKeyEvent {
        it.type == KeyEventType.KeyDown && it.isCtrlPressed && !it.isShiftPressed &&
            it.key == Key.Z && currentUndo()
    }.focusRequester(focus).focusable()
}
