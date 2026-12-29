package com.opencadcloud.bench

/**
 * Only calls touching the Android window hold this gate. CPU packing, disk IO,
 * acquisition joins and asynchronous GPU resource destruction must stay outside.
 */
internal class SurfaceLifetime {
    private var active: Any? = null

    @Synchronized fun begin(): Any = Any().also { active = it }

    @Synchronized fun end() { active = null }

    @Synchronized fun <T> use(token: Any?, operation: () -> T): T? {
        if (token == null || token !== active) return null
        return operation()
    }
}
