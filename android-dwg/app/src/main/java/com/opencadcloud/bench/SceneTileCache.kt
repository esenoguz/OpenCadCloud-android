package com.opencadcloud.bench

import android.opengl.GLES20.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Multiresolution images with atomic publication and bounded, cancellable vector jobs. */
internal class SceneTileCache(
    private val vectors: PacketRenderer,
    private val scene: ScenePackets,
) {
    private data class Image(
        val texture: Int,
        val bounds: FrameCoverage,
        val width: Int,
        val height: Int,
    ) {
        val bytes
            get() = width.toLong() * height * 4
    }

    private data class Work(
        val image: Image,
        val job: PacketRenderer.Job,
        val key: TileLayout.Key?,
        val overview: Boolean = false,
    )

    private val bounds = FrameCoverage.scene(scene.scene)
    private val tiles = LinkedHashMap<TileLayout.Key, Image>(32, .75f, true)
    private var exact: Image? = null
    private var overview: Image? = null
    private val prediction = ZoomPrediction()
    private var previousPredicted = emptyList<TileLayout.Key>()
    private var predicted = emptyList<TileLayout.Key>()
    private var work: Work? = null
    private var framebuffer = 0
    private var program = 0
    private var mappingUniform = 0
    private var imageUniform = 0
    private var positionAttribute = 0
    private var uvAttribute = 0
    private var failed = false
    private var wanted = emptyList<TileLayout.Key>()
    private var view = FrameCoverage(0f, 0f, 1f, 1f)
    private var width = 1
    private var height = 1
    private var moving = false
    private var clear = 0
    private var light = 0f
    var compositedDraws = 0
        private set

    var completedTiles = 0
        private set

    private val quad =
        ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
            flip()
        }

    companion object {
        const val BUDGET = 64L * 1024 * 1024
    }

    private fun delete(image: Image?) {
        image?.let { glDeleteTextures(1, intArrayOf(it.texture), 0) }
    }

    fun close(delete: Boolean = true) {
        if (delete) {
            tiles.values.forEach { delete(it) }
            delete(exact)
            delete(overview)
            delete(work?.image)
            if (framebuffer != 0) glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            if (program != 0) glDeleteProgram(program)
        }
        tiles.clear()
        exact = null
        overview = null
        prediction.reset()
        previousPredicted = emptyList()
        predicted = emptyList()
        work = null
        framebuffer = 0
        program = 0
    }

    fun invalidate() {
        close()
        failed = false
    }

    private fun prepare(): Boolean {
        if (failed) return false
        if (program != 0) return true
        fun shader(type: Int, src: String): Int {
            val id = glCreateShader(type)
            glShaderSource(id, src)
            glCompileShader(id)
            return id
        }
        val vs =
            shader(
                GL_VERTEX_SHADER,
                "attribute vec2 p;attribute vec2 uv;uniform vec4 mapping;varying vec2 t;void main(){t=uv;gl_Position=vec4(p*mapping.xy+mapping.zw,0.,1.);}",
            )
        val fs =
            shader(
                GL_FRAGMENT_SHADER,
                "precision highp float;uniform sampler2D image;varying vec2 t;void main(){gl_FragColor=texture2D(image,t);}",
            )
        program = glCreateProgram()
        glAttachShader(program, vs)
        glAttachShader(program, fs)
        glLinkProgram(program)
        glDeleteShader(vs)
        glDeleteShader(fs)
        val ok = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0 || !vectors.prepare()) {
            close()
            failed = true
            return false
        }
        mappingUniform = glGetUniformLocation(program, "mapping")
        imageUniform = glGetUniformLocation(program, "image")
        positionAttribute = glGetAttribLocation(program, "p")
        uvAttribute = glGetAttribLocation(program, "uv")
        val id = IntArray(1)
        glGenFramebuffers(1, id, 0)
        framebuffer = id[0]
        return true
    }

    private fun image(box: FrameCoverage, w: Int, h: Int): Image? {
        val max = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, max, 0)
        if (w !in 1..max[0] || h !in 1..max[0] || w.toLong() * h * 4 > BUDGET / 3) {
            failed = true
            return null
        }
        val needed = w.toLong() * h * 4
        var resident =
            tiles.values.sumOf { it.bytes } +
                (exact?.bytes ?: 0) +
                (overview?.bytes ?: 0) +
                (work?.image?.bytes ?: 0)
        val eviction = tiles.entries.iterator()
        while (resident + needed > BUDGET && eviction.hasNext()) {
            val old = eviction.next()
            resident -= old.value.bytes
            delete(old.value)
            eviction.remove()
        }
        if (resident + needed > BUDGET) {
            failed = true
            return null
        }
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, id[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        if (glGetError() != GL_NO_ERROR) {
            glDeleteTextures(1, id, 0)
            failed = true
            return null
        }
        return Image(id[0], box, w, h)
    }

    private fun bind(image: Image): Boolean {
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        glFramebufferTexture2D(
            GL_FRAMEBUFFER,
            GL_COLOR_ATTACHMENT0,
            GL_TEXTURE_2D,
            image.texture,
            0,
        )
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return false
        glViewport(0, 0, image.width, image.height)
        return true
    }

    private fun background() {
        glClearColor(
            (clear shr 16 and 255) / 255f,
            (clear shr 8 and 255) / 255f,
            (clear and 255) / 255f,
            1f,
        )
        glClear(GL_COLOR_BUFFER_BIT)
    }

    private fun paint(image: Image, clip: FrameCoverage? = null) {
        if (!image.bounds.intersects(view)) return
        if (clip != null) {
            val l =
                kotlin.math
                    .round((clip.left - view.left) / view.width * width)
                    .toInt()
                    .coerceIn(0, width)
            val b =
                kotlin.math
                    .round((clip.bottom - view.bottom) / view.height * height)
                    .toInt()
                    .coerceIn(0, height)
            val r =
                kotlin.math
                    .round((clip.right - view.left) / view.width * width)
                    .toInt()
                    .coerceIn(l, width)
            val t =
                kotlin.math
                    .round((clip.top - view.bottom) / view.height * height)
                    .toInt()
                    .coerceIn(b, height)
            glEnable(GL_SCISSOR_TEST)
            glScissor(l, b, r - l, t - b)
        }
        glUseProgram(program)
        val box = image.bounds
        glUniform4f(
            mappingUniform,
            box.width / view.width,
            box.height / view.height,
            (box.left + box.right - view.left - view.right) / view.width,
            (box.bottom + box.top - view.bottom - view.top) / view.height,
        )
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_2D, image.texture)
        glUniform1i(imageUniform, 0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        val p = positionAttribute
        val uv = uvAttribute
        quad.position(0)
        glEnableVertexAttribArray(p)
        glVertexAttribPointer(p, 2, GL_FLOAT, false, 16, quad)
        quad.position(2)
        glEnableVertexAttribArray(uv)
        glVertexAttribPointer(uv, 2, GL_FLOAT, false, 16, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        compositedDraws++
        glDisableVertexAttribArray(p)
        glDisableVertexAttribArray(uv)
        glDisable(GL_SCISSOR_TEST)
    }

    fun draw(
        w: Int,
        h: Int,
        z: Float,
        x: Float,
        y: Float,
        isMoving: Boolean,
        color: Int,
        lightValue: Float,
        images: EmbeddedImageBatch?,
        allowRegions: Boolean = true,
        fullFrameFallback: (() -> Boolean)? = null,
        focusX: Float = .5f,
        focusY: Float = .5f,
    ): Boolean {
        width = w
        height = h
        view = FrameCoverage.viewport(w, h, z, x, y)
        moving = isMoving
        clear = color
        light = lightValue
        compositedDraws = 0
        if (!prepare()) return false
        // Reserve two full-size exact images (published + in-flight) before forecasting.
        val tileBytes = (TileLayout.PIXELS + 2L * TileLayout.GUTTER).let { it * it * 4 }
        val slots =
            ((BUDGET - 2L * w * h * 4 - (overview?.bytes ?: 16L * 1024 * 1024)) / tileBytes)
                .toInt()
                .coerceIn(0, 48)
        wanted = TileLayout.visible(view, w / view.width, bounds).take(slots)
        prediction.update(view, System.nanoTime())
        val forecast = prediction.targets(view, w / view.width, bounds, focusX, focusY)
        // Finish useful work across a short direction reversal rather than discarding its cursor.
        predicted =
            (forecast + previousPredicted)
                .distinct()
                .filter { it !in wanted }
                .take((slots - wanted.size).coerceAtLeast(0))
        previousPredicted = forecast.take(12)
        val active = work
        if (
            active != null &&
                !active.overview &&
                ((active.key == null && (moving || active.image.bounds != view)) ||
                    (active.key != null &&
                        active.key !in wanted &&
                        active.key !in predicted &&
                        !TileLayout.keepWork(active.key, view, w / view.width)))
        ) {
            delete(active.image)
            work = null
        }
        val settled = exact
        if (
            settled != null && settled.bounds == view && settled.width == w && settled.height == h
        ) {
            paint(settled)
            return true
        }
        // A cached image is a complete rendering, including its opaque background.
        // Prefer a uniform-density complete image before the coverage-safe coarse fallback.
        if (
            settled != null && TileLayout.reusable(settled.bounds, settled.width, view, w, bounds)
        ) {
            paint(settled)
            return true
        }
        val complete = TileLayout.completeLevel(view, w / view.width, bounds, tiles.keys)
        if (complete.isEmpty()) {
            // Prefer complete, current-camera overscan reuse over synchronous partial fills.
            if (fullFrameFallback?.invoke() == true) {
                compositedDraws = 1
                return true
            }
            // An overview is usable only at its native scale and as one complete image.
            // Never magnify it beyond normal cache limits or overlay isolated detail patches.
            overview?.let { image ->
                if (TileLayout.reusable(image.bounds, image.width, view, w, bounds)) {
                    paint(image)
                    return true
                }
            }
            return allowRegions && drawUncovered(images)
        }
        for (key in complete) paint(tiles.getValue(key), key.bounds)
        return true
    }

    /** Reuse covered regions; never redraw those regions just because another cell is cold. */
    private fun drawUncovered(images: EmbeddedImageBatch?): Boolean {
        val candidates =
            tiles.entries
                .filter {
                    val ratio = (width / view.width) / (it.value.width / it.value.bounds.width)
                    ratio in .75f..1.35f && it.key.bounds.intersects(view)
                }
                .map { it.value to it.key.bounds }
                .toMutableList()
        exact?.let {
            val ratio = (width / view.width) / (it.width / it.bounds.width)
            if (ratio in .75f..1.35f) candidates.add(0, it to it.bounds)
        }
        var missing = listOf(view)
        val covered = ArrayList<Pair<Image, FrameCoverage>>()
        for ((image, box) in candidates) {
            val next = ArrayList<FrameCoverage>()
            for (region in missing) {
                region.intersection(box)?.let { covered.add(image to it) }
                next.addAll(region.subtract(box))
            }
            missing = next
            if (missing.size > 16) return false
        }
        // Several synchronous region passes repeat block traversal and driver submissions.
        // A single authoritative frame is cheaper and coherent at fragmented cache boundaries.
        if (covered.isEmpty() || missing.size > 4) return false
        for ((image, region) in covered) paint(image, region)
        for (region in missing) {
            val l =
                kotlin.math
                    .round((region.left - view.left) / view.width * width)
                    .toInt()
                    .coerceIn(0, width)
            val r =
                kotlin.math
                    .round((region.right - view.left) / view.width * width)
                    .toInt()
                    .coerceIn(l, width)
            val b =
                kotlin.math
                    .round((region.bottom - view.bottom) / view.height * height)
                    .toInt()
                    .coerceIn(0, height)
            val t =
                kotlin.math
                    .round((region.top - view.bottom) / view.height * height)
                    .toInt()
                    .coerceIn(b, height)
            if (l == r || b == t) continue
            val box =
                FrameCoverage(
                    view.left + l * view.width / width,
                    view.bottom + b * view.height / height,
                    view.left + r * view.width / width,
                    view.bottom + t * view.height / height,
                )
            glViewport(l, b, r - l, t - b)
            glEnable(GL_SCISSOR_TEST)
            glScissor(l, b, r - l, t - b)
            vectors.advance(vectors.job(scene, box, r - l, t - b), light, images, unlimited = true)
            glDisable(GL_SCISSOR_TEST)
        }
        glViewport(0, 0, width, height)
        return true
    }

    /**
     * Seed the current view only from a fresh completed vector frame. Never recapture a scaled
     * cached/composited frame; reusing the texture allocation does not resample old pixels.
     */
    fun capture() {
        if (failed || !prepare()) return
        if (exact?.bounds == view && exact?.width == width && exact?.height == height) return
        val previous = exact
        val img =
            if (previous != null && previous.width == width && previous.height == height)
                previous.copy(bounds = view)
            else image(view, width, height) ?: return
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glBindTexture(GL_TEXTURE_2D, img.texture)
        glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height)
        if (glGetError() != GL_NO_ERROR) {
            if (img.texture != previous?.texture) delete(img)
            else {
                delete(exact)
                exact = null
            }
            return
        }
        if (img.texture != previous?.texture) delete(exact)
        exact = img
        trim()
    }

    private fun trim() {
        var bytes =
            tiles.values.sumOf { it.bytes } +
                (exact?.bytes ?: 0) +
                (overview?.bytes ?: 0) +
                (work?.image?.bytes ?: 0)
        val iterator = tiles.entries.iterator()
        while (bytes > BUDGET && iterator.hasNext()) {
            val entry = iterator.next()
            bytes -= entry.value.bytes
            delete(entry.value)
            iterator.remove()
        }
    }

    /**
     * At most one bounded vector slice per display frame. Completed textures alone become visible.
     */
    fun advance(images: EmbeddedImageBatch?, frameStarted: Long = System.nanoTime()): Boolean {
        if (failed || !prepare()) return false
        val remaining =
            ((if (moving) 6_000_000L else 10_000_000L) - (System.nanoTime() - frameStarted))
                // A slow device must still eventually finish exact refinement when idle.
                .coerceAtLeast(if (moving) 500_000L else 4_000_000L)
        if (remaining <= 0)
            return work != null ||
                overview == null ||
                (!moving && !exactReady) ||
                (wanted + predicted).any { !tiles.containsKey(it) }
        if (work == null) {
            var key: TileLayout.Key? = null
            val img =
                if (overview == null) {
                    val scale = 2048f / maxOf(bounds.width, bounds.height).coerceAtLeast(1e-6f)
                    image(
                        bounds,
                        (bounds.width * scale).toInt().coerceAtLeast(1),
                        (bounds.height * scale).toInt().coerceAtLeast(1),
                    )
                } else if (
                    !moving &&
                        (exact?.bounds != view || exact?.width != width || exact?.height != height)
                ) {
                    image(view, width, height)
                } else {
                    key = (wanted + predicted).firstOrNull { !tiles.containsKey(it) }
                    key?.let {
                        image(
                            it.padded,
                            TileLayout.PIXELS + 2 * TileLayout.GUTTER,
                            TileLayout.PIXELS + 2 * TileLayout.GUTTER,
                        )
                    }
                }
            if (img == null) return false
            work =
                Work(
                    img,
                    vectors.job(scene, img.bounds, img.width, img.height),
                    key,
                    overview == null,
                )
            trim()
            if (!bind(img)) {
                delete(img)
                work = null
                failed = true
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
                glViewport(0, 0, width, height)
                return false
            }
            background()
        }
        val active = work ?: return false
        if (
            !bind(active.image) ||
                !vectors.advance(
                    active.job,
                    light,
                    images,
                    moving = moving,
                    availableNanos = remaining,
                )
        ) {
            failed = true
            delete(active.image)
            work = null
        } else if (active.job.complete) {
            when {
                active.overview -> {
                    delete(overview)
                    overview = active.image
                }
                active.key != null -> {
                    delete(tiles.put(active.key, active.image))
                    completedTiles++
                }
                else -> {
                    delete(exact)
                    exact = active.image
                }
            }
            work = null
            trim()
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        return !failed &&
            (work != null ||
                (!moving && exact?.bounds != view) ||
                (wanted + predicted).any { !tiles.containsKey(it) })
    }

    val cacheReady
        get() = exact != null

    val exactReady
        get() = exact?.bounds == view && exact?.width == width && exact?.height == height
}
