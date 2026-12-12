package com.opencadcloud.bench

/** Qualified same-version container writers; native preservation checks remain authoritative. */
internal object MarkupVersions {
    fun supports(signature: String): Boolean =
        signature in setOf("AC1015", "AC1018", "AC1021", "AC1024", "AC1027", "AC1032")
}
