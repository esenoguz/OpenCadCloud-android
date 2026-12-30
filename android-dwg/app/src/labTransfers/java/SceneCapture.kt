package com.opencadcloud.bench

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import java.io.File

/** One frame per private surface. Read back before present, without capturing the display. */
internal fun captureScene(context: Context, scene: RenderScene, file: File): ByteArray {
    val manager = context.getSystemService(ActivityManager::class.java)
    val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    val budget = DecoderMemory.gpuBytes(info.totalMem, info.availMem, info.threshold)
    check(!info.lowMemory && budget >= 48L * 1024 * 1024)
    check(VulkanScene.streamingMode(scene, budget) == false)
    val packet = VulkanScene(scene)
    val width = 1440
    val height = 1000
    val texture = SurfaceTexture(false)
    texture.setDefaultBufferSize(width, height)
    val surface = Surface(texture)
    var renderer = 0L
    try {
        renderer = VulkanNative.begin(0L, surface, packet.records, budget)
        check(renderer != 0L)
        scene.gpuLayers?.palette?.let { VulkanNative.layers(renderer, it) }
        if (VulkanNative.upload(renderer, packet.buffers.toTypedArray(), packet.uploadSizes, packet.models,
                packet.pixels, packet.images, packet.streamId, -1, null, packet.compactFillId)) {
            VulkanNative.completeLines(renderer, scene.vertices)
        }
        VulkanNative.style(renderer, DARK_BACKGROUND_ARGB, false, false)
        val deadline = SystemClock.elapsedRealtime() + 3000
        var acquired = VulkanNative.acquire(renderer)
        while (acquired == 0 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(5)
            acquired = VulkanNative.acquire(renderer)
        }
        check(acquired == 1)
        LabFrameCapture.capture(renderer, file.path)
        check(VulkanNative.draw(renderer, .9f * height / width, .9f, 0f, 0f, 2,
            0f, 0f, 0f, 0f, 0, false, 0) == 1)
        check(file.length() == 4L * width * height)
        val pixels = file.readBytes()
        check(pixels.indices.step(4).count { pixels[it] != pixels[0] } > 100) { "Blank frame" }
        return pixels
    } finally {
        if (renderer != 0L) VulkanNative.destroy(renderer)
        surface.release()
        texture.release()
    }
}

private object LabFrameCapture {
    external fun capture(handle: Long, path: String)
}
