package com.opencadcloud.bench

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Restricts automatic transfers; explicit user-requested file downloads remain available. */
internal object SyncNetworkPolicy {
    fun observe(context: Context, manual: Boolean = false) = callbackFlow<Pair<Boolean, Boolean>> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val prefs = context.getSharedPreferences("sync-network", Context.MODE_PRIVATE)
        fun publish(caps: NetworkCapabilities?) {
            val restricted = wifiOnly(context)
            trySend(restricted to permits(restricted, caps, manual))
        }
        fun refresh() = publish(manager.getNetworkCapabilities(manager.activeNetwork))
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            refresh()
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            // Synchronous queries inside callbacks can still report the previous default network.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = publish(caps)
            override fun onLost(network: Network) = publish(null)
        }
        manager.registerDefaultNetworkCallback(callback)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        refresh()
        awaitClose {
            manager.unregisterNetworkCallback(callback)
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }.distinctUntilChanged()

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
        return permits(wifiOnly(context), manager.getNetworkCapabilities(manager.activeNetwork), manual)
    }

    private fun permits(restricted: Boolean, caps: NetworkCapabilities?, manual: Boolean) =
        permits(
            restricted,
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            manual,
        )
}
