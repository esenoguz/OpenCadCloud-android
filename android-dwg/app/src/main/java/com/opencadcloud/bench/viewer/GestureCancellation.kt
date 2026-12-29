package com.opencadcloud.bench

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.motionEventSpy

/** Track the initiating pointer: cancellation of a second palm must not erase the pen stroke. */
internal class GestureCancellation {
    private var primary = -1
    var active = false
        private set
    var cancelled = false
        private set

    fun observe(action: Int, flags: Int, pointer: Int) {
        if (action == 0) active = true
        if (action == 1 || action == 3) active = false
        when {
            action == 0 -> {
                primary = pointer
                cancelled = false
            }
            action == 3 -> cancelled = true
            (action == 1 || action == 6) && flags and 0x20 != 0 && pointer == primary ->
                cancelled = true
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.trackCancellation(state: GestureCancellation): Modifier = motionEventSpy {
    state.observe(it.actionMasked, it.flags, it.getPointerId(it.actionIndex))
}
