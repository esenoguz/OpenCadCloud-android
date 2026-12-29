package com.opencadcloud.bench

import android.content.Context
import android.util.Log
import java.io.File

private typealias PreparedLayer = RendererController.Prepared

/** All variants share the initial camera frame. Only ordered packets can be presented. */
internal class LayerScenes(context: Context) {
    private val worker = LayerPreparation(context)
    private val hints = context.getSharedPreferences("layer-preparation", Context.MODE_PRIVATE)
    private var source: File? = null
    private var binding: DraftBinding? = null
    private var inventory = emptyList<DwgLayer>()
    private val ready = LinkedHashMap<Map<String, Boolean>, PreparedLayer>(4, .75f, true)
    private var initial = emptyMap<String, Boolean>()
    private var displayedBase: Map<String, Boolean>? = null
    private var activeLayer = ""
    private var running: Map<String, Boolean>? = null
    private var requested: Map<String, Boolean>? = null
    private var completion: ((PreparedLayer?) -> Unit)? = null
    private val pending = ArrayDeque<LayerVisibility>()
    private var started = false

    fun panelOpened() {
        if (source == null || inventory.isEmpty()) return
        if (ready.values.none { it.data.gpuLayers?.needsDecoder == false }) worker.prime()
    }

    fun reset() {
        worker.cancel()
        ready.clear()
        displayedBase = null
        pending.clear()
        running = null
        requested = null
        completion = null
        source = null
        binding = null
        inventory = emptyList()
        started = false
    }

    // A volatile drawing can reuse its resident palette and pick index.
    // Without a durable source it must never start background decoding.
    fun attach(file: File?, draft: DraftBinding?, layers: List<DwgLayer>, visible: LayerVisibility,
               currentLayerId: String, prepared: PreparedLayer) {
        reset()
        require(if (prepared.data.volatileStorage) file == null && draft == null
            else file != null && draft != null)
        source = file
        binding = draft
        inventory = layers
        initial = visible.overrides
        activeLayer = currentLayerId
        if (prepared.data.gpuLayers?.ordered != false) {
            ready[initial] = prepared
            displayedBase = initial
        }
    }

    /** A hint schedules work only. It never applies a previous selection to another drawing. */
    fun warm() {
        if (started || source == null || inventory.isEmpty()) return
        started = true
        val hint = hints.getString("single", null)
        val likely = predictedLayer(inventory, hint, activeLayer)
        val scene = ready[initial]?.data ?: return
        val bytes = scene.lineGpuBytes.toLong() + scene.fillGpuBytes
        pending.addAll(warmSelections(inventory, likely, bytes, scene.unusedLayers, ::canShow))
        if (!BuildConfig.PRODUCTION) Log.i("LayerPrepare", "unused=${scene.unusedLayers.size} total=${inventory.size} queued=${pending.size}")
        warmNext()
    }

    // Never merge proofs across scenes. A child that was skipped inside a hidden
    // block can become relevant as soon as the parent is enabled.
    fun canShow(next: LayerVisibility): Boolean = lookup(next) != null

    private fun lookup(next: LayerVisibility): PreparedLayer? {
        // Restore the exact initial view even after displaying previously
        // omitted layers, including blocks with different mesh grouping.
        if (next.overrides == initial) return ready[initial]
        // Prefer resident geometry for all other compatible edits.
        // An all-on decode can service many subsequent edits without a GPU upload.
        fun matches(base: Map<String, Boolean>, packet: PreparedLayer) =
            canShowLayers(base, next, packet.data.unusedLayers, packet.data.gpuLayers, inventory)
        val active = displayedBase
        if (active != null) {
            val packet = ready[active]
            if (packet != null && matches(active, packet)) return packet
        }
        ready[next.overrides]?.let { return it }
        val match = ready.entries.firstOrNull { (base, packet) ->
            base != active && matches(base, packet)
        } ?: return null
        return ready[match.key]
    }

    private fun warmNext() {
        if (running != null) return
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (!canShow(next)) {
                prepare(next, userSelection = false)
                return
            }
        }
        if (!BuildConfig.PRODUCTION) Log.i("LayerPrepare", "ready=true hidden=${inventory.count { !it.visible }} variants=${ready.size}")
    }

    fun preview(next: LayerVisibility, view: DrawingView?) {
        if (requested != null) return
        val packet = lookup(next)
        if (packet == null) {
            view?.prepareDevice(forLayer = true)
            if (next.overrides != running) prepare(next)
        } else if (packet === displayedBase?.let(ready::get)) {
            val gpu = packet.data.gpuLayers ?: return
            view?.stageLayer(packet.data, gpu.previewPalette(next.hiddenIds(inventory)))
        } else {
            view?.prepareDevice(forLayer = true)
        }
    }

    private fun prepare(next: LayerVisibility, userSelection: Boolean = true) {
        val file = source ?: return
        val draft = binding ?: return
        val key = next.overrides
        val interrupted = running
        if (interrupted != null && interrupted == LayerVisibility().change(inventory, true).overrides) {
            pending.add(LayerVisibility(interrupted))
        }
        running = key
        // The palette cannot reproduce this selection. Filter before ordered tile packing.
        worker.start(file, draft.revision, next.specification(draft.frame, keepFrame = true), userSelection) { result ->
            if (binding != draft || running != key) return@start
            running = null
            if (result?.data?.gpuLayers?.ordered == true) {
                ready[key] = result
                while (ready.size > 3) ready.remove(ready.keys.first { it != initial && it != displayedBase })
            } else {
                Log.w("LayerPrepare", "Ordered scene unavailable")
            }
            if (requested == key) {
                val callback = completion
                requested = null
                completion = null
                callback?.invoke(ready[key])
            }
            if (binding == draft) warmNext()
        }
    }

    fun select(next: LayerVisibility, show: (PreparedLayer?) -> Unit) {
        val key = next.overrides
        val single = key.keys.singleOrNull()
        if (single != null && source != null) {
            inventory.firstOrNull { it.id == single }?.let {
                hints.edit().putString("single", layerHint(it.name)).apply()
            }
        }
        requested = null
        completion = null
        val cached = lookup(next)
        val mode = when {
            cached != null && ready[key] === cached -> "prepared"
            cached?.data?.gpuLayers != null -> "palette"
            cached != null -> "unchanged"
            running == key -> "inFlight"
            else -> "new"
        }
        if (!BuildConfig.PRODUCTION) Log.i("LayerSelect", "mode=$mode")
        // Both a cache hit and LayerPreparation's completion run on the main looper.
        // Reapply even the initial palette when coming back from a previous edit.
        fun display(packet: PreparedLayer?) {
            displayedBase = ready.entries.firstOrNull { it.value === packet }?.key
            packet?.data?.gpuLayers?.update(next.hiddenIds(inventory))
            show(packet)
        }
        if (cached != null || source == null) {
            display(cached)
            return
        }
        requested = key
        completion = ::display
        if (running != key) prepare(next)
    }
}

internal fun canReuseDefaultLayers(
    next: LayerVisibility, gpu: GpuLayers?, inventory: List<DwgLayer>,
): Boolean {
    if (gpu == null || next.overrides.keys.any { id -> inventory.none { it.id == id } }) return false
    return canShowLayers(emptyMap(), next, emptySet(), gpu, inventory)
}

internal fun canShowLayers(
    base: Map<String, Boolean>, next: LayerVisibility, unused: Set<String>, gpu: GpuLayers?,
    inventory: List<DwgLayer> = emptyList(),
): Boolean {
    if (gpu == null) return sameLayerGeometry(base, next.overrides, unused)
    if (!gpu.ordered) return false
    if (base == next.overrides) return true
    val decoded = LayerVisibility(base)
    if (!gpu.canChange(decoded, next)) return false
    // Native masks include omitted layers. Also check the DWG defaults explicitly:
    // a palette can hide emitted content but cannot resurrect an absent entity.
    return inventory.none { !decoded.visible(it) && next.visible(it) }
}

internal fun sameLayerGeometry(
    base: Map<String, Boolean>, target: Map<String, Boolean>, unused: Set<String>,
): Boolean {
    fun agrees(id: String) = id in unused || base[id] == target[id]
    return base.keys.all(::agrees) && target.keys.all(::agrees)
}

/** Keep the initial packet plus at most two candidates. Never fan out across a large DWG. */
internal fun warmSelections(
    layers: List<DwgLayer>, likely: LayerVisibility?, geometryBytes: Long, unused: Set<String>,
    canShow: (LayerVisibility) -> Boolean = { unused.containsAll(it.overrides.keys) },
): List<LayerVisibility> {
    val candidates = linkedSetOf<LayerVisibility>()
    val defaults = LayerVisibility()
    if (layers.any { !it.visible }) candidates.add(defaults.change(layers, true))
    // Large drawings often have a single local annotation layer over many referenced layers.
    // Prepare its exact ordered counterpart without touching the current visibility.
    if (geometryBytes >= 64L * 1024 * 1024) {
        val annotations = layers.filter { it.applicationLayer && it.visible && it.id !in unused }
        if (annotations.isNotEmpty()) candidates.add(defaults.change(annotations, false))
    }
    if (likely != null) candidates.add(likely)
    return candidates.filterNot(canShow).take(2)
}

internal fun layerHint(name: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(name.lowercase().toByteArray()).digestHex()

internal fun predictedLayer(layers: List<DwgLayer>, hint: String?, activeLayer: String = ""): LayerVisibility? {
    val previous = hint?.let { layers.firstOrNull { layer -> layerHint(layer.name) == it } }
    val layer = previous ?: layers.firstOrNull { it.id == activeLayer } ?: return null
    return LayerVisibility().change(listOf(layer), !layer.visible)
}
