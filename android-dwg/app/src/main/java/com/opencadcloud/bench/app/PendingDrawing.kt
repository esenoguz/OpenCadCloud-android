package com.opencadcloud.bench

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

internal fun Lifecycle.cancelPendingDrawing(cancel: () -> Unit) {
    addObserver(LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) cancel()
    })
}
