package com.opencadcloud.bench

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Restricts automatic transfers; explicit user-requested file downloads remain available. */
internal object SyncNetworkPolicy {
    fun wifiOnly(context: Context) =
        context
            .getSharedPreferences("sync-network", Context.MODE_PRIVATE)
            .getBoolean("wifi-only", false)

    fun setWifiOnly(context: Context, value: Boolean) {
        context
            .getSharedPreferences("sync-network", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("wifi-only", value)
            .apply()
        DrawingSync.schedule(context, replace = true)
    }

    fun permits(wifiOnly: Boolean, connected: Boolean, wifi: Boolean, manual: Boolean = false) =
        connected && (manual || !wifiOnly || wifi)

    fun allows(context: Context, manual: Boolean = false): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        return permits(
            wifiOnly(context),
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            manual,
        )
    }
}
