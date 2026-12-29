package com.opencadcloud.bench

/** Qualified same-version container writers; native preservation checks remain authoritative. */
internal object MarkupVersions {
    fun supports(signature: String): Boolean =
        signature == "AC1024" || signature == "AC1027" || signature == "AC1032"
}
