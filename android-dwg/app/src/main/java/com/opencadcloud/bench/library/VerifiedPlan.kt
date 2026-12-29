package com.opencadcloud.bench

import android.content.Context
import android.util.Base64
import java.security.MessageDigest

// Call only after semantic verification by the authored writer and exact disk readback.
internal fun registerVerifiedPlan(app: Context, bytes: ByteArray) {
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
    val key = Base64.encodeToString(hash, Base64.NO_WRAP)
    check(app.getSharedPreferences("verified-exports", Context.MODE_PRIVATE)
        .edit().putBoolean(key, true).commit())
}
