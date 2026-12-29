package com.opencadcloud.bench

/** Stable preference keys; only supported object-snap modes are exposed. */
enum class SnapMode(val label: String) {
    ENDPOINT("Uç nokta"),
    MIDPOINT("Orta nokta"),
    CENTER("Merkez"),
    QUADRANT("Çeyrek nokta"),
    TANGENT("Teğet"),
    GEOMETRIC_CENTER("Geometrik merkez"),
    NODE("Düğüm"),
    INTERSECTION("Kesişim"),
    PERPENDICULAR("Dik"),
    NEAREST("En yakın nokta"),
    APPARENT_INTERSECTION("Görünür kesişim"),
    PARALLEL("Paralel"),
}

data class SnapOptions(val enabled: Set<SnapMode> = SnapMode.entries.toSet()) {
    operator fun contains(mode: SnapMode) = mode in enabled

    fun accepts(kind: Int): Boolean =
        when (kind) {
            0 -> SnapMode.ENDPOINT in this
            1 -> SnapMode.MIDPOINT in this
            2 -> SnapMode.CENTER in this
            3 -> SnapMode.QUADRANT in this
            10 -> SnapMode.TANGENT in this
            6 -> SnapMode.GEOMETRIC_CENTER in this
            7 -> SnapMode.NODE in this
            else -> false
        }
}
