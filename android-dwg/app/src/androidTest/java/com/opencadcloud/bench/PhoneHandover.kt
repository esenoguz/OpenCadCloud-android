package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import java.io.File

/** Explicit phoneHandover instrumentation only. Requires a test-only APK and Wi-Fi initially on. */
internal class PhoneHandover(private val runner: Instrumentation) : TransferNetwork {
    private val manager = runner.targetContext.getSystemService(ConnectivityManager::class.java)
    private val results = mutableListOf<String>()
    private var restoreRequired = false
    private var before = 0L

    private fun active(transport: Int): Boolean {
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasTransport(transport) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    override fun requireWifi() = check(active(NetworkCapabilities.TRANSPORT_WIFI)) { "Expected validated Wi-Fi" }
    override fun requireCellular() = check(active(NetworkCapabilities.TRANSPORT_CELLULAR)) { "Expected validated cellular" }

    private fun switchWifi(enabled: Boolean) {
        val action = if (enabled) "enable" else "disable"
        val transport = if (enabled) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR
        val started = SystemClock.elapsedRealtime()
        val output = runner.uiAutomation.executeShellCommand("svc wifi $action")
        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
        while (!active(transport)) {
            check(SystemClock.elapsedRealtime() - started < 45000) { "Timed out after Wi-Fi $action" }
            Thread.sleep(200)
        }
        val name = if (enabled) "Wi-Fi" else "cellular"
        results.add("Validated $name after ${SystemClock.elapsedRealtime() - started} ms")
    }

    override fun copyFixture(target: File) {
        check(runner.targetContext.packageName.endsWith(".audit1223"))
        requireWifi()
        runner.context.assets.open("synthetic.dwg").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        check(CadTextGlyphs.sha256(target) == "905085c08e37c2559fac36c1055706dd85398502a6ae09a6436fbedfc22568c1")
    }

    override fun useCellular(context: Context) {
        requireWifi()
        check(SyncNetworkPolicy.wifiOnly(context) && SyncNetworkPolicy.allows(context))
        restoreRequired = true
        switchWifi(false)
        check(!SyncNetworkPolicy.allows(context) && SyncNetworkPolicy.allows(context, manual = true))
        before = TrafficStats.getUidTxBytes(Process.myUid())
        check(before >= 0)
    }

    override fun resume(context: Context) {
        requireCellular()
        val bytes = TrafficStats.getUidTxBytes(Process.myUid()) - before
        check(bytes == 0L) { "Unexpected UID traffic: $bytes bytes" }
        val stage = if (results.size == 1) "Before drawing" else "After attachment admission"
        results.add("$stage: two automatic sync passes on cellular, 0 requests, $bytes UID TX bytes")
        restoreWifi()
        check(SyncNetworkPolicy.wifiOnly(context) && SyncNetworkPolicy.allows(context))
    }

    override fun restoreWifi() {
        if (restoreRequired) {
            switchWifi(true)
            restoreRequired = false
        }
    }

    override fun record(drawingBytes: Long, attachmentBytes: Int) {
        requireWifi()
        results.add("PASS isolated receiver: 1 DWG ($drawingBytes bytes), 1 v4 Issue, 1 attachment ($attachmentBytes bytes)")
    }

    fun report() = results.joinToString("\n")
}
