package com.opencadcloud.bench

// Do not expose unidentified catalog rows while any layer is hidden.
internal fun DraftEntry.visibleOn(hidden: Set<String>): Boolean =
    hidden.isEmpty() || (layerId != null && layerId !in hidden)

internal fun readDraftFile(file: java.io.File, ox: Double, oy: Double, scale: Double): List<DraftEntry> {
    require(file.length() in 2L..16L * 1024 * 1024)
    val bytes = file.readBytes()
    val entries = if (bytes.firstOrNull() == 'O'.code.toByte()) packedDrafts(bytes, ox, oy, scale)
        else readDraftCatalog(bytes.decodeToString(), ox, oy, scale)
    // This runs in the same background job as parsing, never on the first tap.
    return if (entries.size >= 1024) IndexedDrafts(entries) else entries
}

internal fun packedDrafts(bytes: ByteArray, ox: Double, oy: Double, scale: Double): List<DraftEntry> {
    require(ox.isFinite() && oy.isFinite() && scale.isFinite() && scale > 0)
    val input = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    require(input.int == 0x3143444f) // ODC1
    val count = input.int
    require(count in 0..input.remaining() / 58)
    val handles = HashSet<Long>(count)
    val layers = HashMap<Long, String>()
    val entries = ArrayList<DraftEntry>(count)
    repeat(count) {
        val kind = input.get().toInt()
        val entry = if (kind == 2) {
            val length = input.int
            require(length in 1..input.remaining())
            val start = input.position()
            input.position(start + length)
            val row = bytes.decodeToString(start, start + length)
            readDraftCatalog("[$row]", ox, oy, scale).single().also { require(it.command.dimension) }
        } else {
            require(kind == 0 || kind == 1)
            val closed = input.get().toInt()
            require(closed in 0..kind)
            val color = input.short.toInt()
            val handle = input.long
            val layer = input.long
            val rgb = input.int
            val n = input.short.toInt()
            val tool = if (kind == 0) DraftTool.LINE else DraftTool.POLYLINE
            require(handle > 0 && layer != 0L && rgb in -1..0xffffff && n in (2 + closed)..tool.limit)
            val source = List(n) { MeasurePoint(input.double, input.double) }
            val points = source.map { MeasurePoint((it.x - ox) / scale, (it.y - oy) / scale) }
            val cmd = DraftCommand(tool, points, closed == 1, color = color, handle = handle, sourcePoints = source)
            require(cmd.validColor())
            if (!cmd.valid()) return@repeat
            DraftEntry(handle, cmd, layers.getOrPut(layer) { layer.toULong().toString() }, rgb.takeIf { it >= 0 })
        }
        require(handles.add(entry.handle))
        entries.add(entry)
    }
    require(!input.hasRemaining())
    return entries
}

internal fun readDraftCatalog(json: String, ox: Double, oy: Double, scale: Double): List<DraftEntry> {
    require(ox.isFinite() && oy.isFinite() && scale.isFinite() && scale > 0) {
        "Çizimi yeniden açın."
    }
    val data = org.json.JSONArray(json)
    val handles = HashSet<Long>()
    return (0 until data.length()).mapNotNull { i ->
        val item = data.getJSONObject(i)
        val handle = item.getString("handle").toLong(16)
        require(handle > 0 && handles.add(handle)) { "Çizimi yeniden açın." }
        val raw = item.getJSONArray("points")
        val source = List(raw.length()) { j ->
            val a = raw.getJSONArray(j)
            MeasurePoint(a.getDouble(0), a.getDouble(1))
        }
        val definition = item.optJSONArray("dimensionPoint")?.let {
            require(it.length() == 2)
            MeasurePoint(it.getDouble(0), it.getDouble(1))
        }
        fun normalize(p: MeasurePoint) = MeasurePoint((p.x - ox) / scale, (p.y - oy) / scale)
        val height = item.getDouble("height").takeIf { it > 0 }
        val command =
            DraftCommand(
                DraftTool.entries[item.getInt("kind")],
                source.map(::normalize),
                item.optInt("closed") == 1,
                color = item.getInt("color"),
                textHeight = height?.div(scale),
                handle = handle,
                dimensionPoint = definition?.let(::normalize),
                sourcePoints = if (definition == null) source else source + definition,
                sourceHeight = height,
            )
        // Entity IDs use hexadecimal, layer IDs use the viewer's decimal strings.
        val layerId = item.optString("layerHandle").toULongOrNull()?.takeIf { it > 0uL }?.toString()
        val rgb = item.optInt("layerRgb", -1).takeIf { it in 0..0xffffff }
        if (command.valid() && command.validColor()) DraftEntry(handle, command, layerId, rgb)
        else null
    }
}
