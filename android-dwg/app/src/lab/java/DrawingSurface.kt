package com.opencadcloud.bench

internal open class DrawingSurface(context: android.content.Context) : android.view.SurfaceView(context) {
    @Volatile internal var benchmarkFrame: ((Boolean) -> Unit)? = null
    protected fun frameSubmitted(coarse: Boolean) { benchmarkFrame?.invoke(coarse) }
}
