package com.opencadcloud.bench

import android.app.Instrumentation
import android.content.ComponentName
import android.os.Bundle
import android.os.ResultReceiver
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Cancel at the decoder callback boundary, before any scene is accepted. */
internal fun Instrumentation.checkDecoderRetirement(report: Bundle) {
    val app = targetContext
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "decoder-retire").toFile()
    val bytes = CadFixtures.sample()
    val input = File(root, "input.dwg").apply { writeBytes(bytes) }
    val key = "a".repeat(64)
    val output = File(root, "$key.scene")
    val broker = DecodeFileBroker(app, input, output)
    val args = Bundle().apply {
        putString("input", input.path)
        putString("output", output.path)
        putString("layerOverrides", "ordered:")
        putBinder("files", broker)
    }
    val done = CountDownLatch(1)
    var calls = 0
    var releases = 0
    var lost = false
    var first = -1
    val connection = DecodeConnection(app, { releases++; done.countDown() }, { lost = true })
    try {
        val denied = File(root, "other.dwg")
        check(runCatching { broker.open(denied.path, OsConstants.O_CREAT or OsConstants.O_RDWR).close() }.isFailure)
        check(!denied.exists())
        runOnMainSync {
            connection.bind(args) { code, _ ->
                calls++
                first = code
                connection.finish()
            }
        }
        check(done.await(60, TimeUnit.SECONDS))
        broker.endDecode(false, SceneDirectory(root, key))
        check(!output.exists() && !File(root, "$key.occ").exists())
        output.writeText("next")
        check(runCatching { broker.alter(output.path, null) }.isFailure)
        check(runCatching { broker.open(output.path, OsConstants.O_TRUNC or OsConstants.O_RDWR).close() }.isFailure)
        @Suppress("DEPRECATION")
        val receiver = checkNotNull(args.getParcelable<ResultReceiver>("receiver"))
        receiver.send(2, Bundle())
        receiver.send(1, Bundle())
        runOnMainSync { connection.onServiceDisconnected(ComponentName(app, DecodeService::class.java)) }
        check(calls == 1 && releases == 1 && !lost && first in setOf(1, 4, 5)) { "$calls/$releases/$lost/$first" }
        check(output.readText() == "next" && input.readBytes().contentEquals(bytes))
        report.putInt("cancelAt", first)
        report.putString("retired", "late replies and file writes declined")
    } finally {
        runOnMainSync { connection.finish() }
        broker.retire()
        root.deleteRecursively()
    }
}
