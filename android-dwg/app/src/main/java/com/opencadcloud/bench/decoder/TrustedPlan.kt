package com.opencadcloud.bench

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import com.opencadcloud.acadrust.CadEngine
import java.security.MessageDigest

internal fun trustedPlan(context: Context, hash: String): String? {
    if (hash.length != 64) return null
    val bytes = ByteArray(32) { hash.substring(2 * it, 2 * it + 2).toIntOrNull(16)?.toByte() ?: return null }
    val key = Base64.encodeToString(bytes, Base64.NO_WRAP)
    return key.takeIf { context.getSharedPreferences("verified-exports", Context.MODE_PRIVATE).getBoolean(it, false) }
}

private fun planBytes(
    input: String,
    key: String?,
    allowLargeRead: ((Long) -> Boolean)? = null,
    limit: Long = DecoderMemory.EXTERNAL_EDIT_BYTES,
): ByteArray? {
    val broker = DecodeFiles.broker
    val size = broker.size(input)
    if (key == null) {
        if (size !in 6L..limit) return null
        if (size > DecoderMemory.SMALL_EXTERNAL_BYTES && allowLargeRead?.invoke(size) != true) return null
    }
    require(size in 1L..8388608L)
    val bytes = ByteArray(size.toInt())
    // The compatibility decoder must still see offset zero on a shared RAM descriptor.
    broker.open(input, OsConstants.O_RDONLY).use { fd ->
        var offset = 0
        while (offset < bytes.size) {
            val n = Os.pread(fd.fileDescriptor, bytes, offset, bytes.size - offset, offset.toLong())
            check(n > 0)
            offset += n
        }
        check(Os.fstat(fd.fileDescriptor).st_size == size)
    }
    if (key != null) {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        require(Base64.encodeToString(digest, Base64.NO_WRAP) == key)
    }
    return bytes
}

internal fun externalLinePoints(note: String, color: Int, operation: Int, handle: Long): DoubleArray? {
    if (color !in markupPalette && !(handle > 0 && color == BY_LAYER)) return null
    return when {
        operation == 3 && handle == 0L -> parsePlanLine(note)
        // External deletion compares the original endpoints before removing the handle.
        operation in 4..5 && handle > 0L -> parsePlanLine(note, handle)
        else -> null
    }
}

// Only called in the isolated writer. Never register a foreign result as an
// authored plan. A declined candidate has not touched the output descriptor.
internal fun tryExternalLine(
    input: String, output: String, note: String, color: Int, operation: Int, handle: Long,
    indexedScene: Boolean, allowLargeEdit: (Long) -> Boolean,
    visibleLayer: Long = 0L,
): Boolean {
    val indexed = DecoderMemory.blockEdit(DecodeFiles.broker.size(input), indexedScene)
    val xy = externalLinePoints(note, color, operation, handle) ?: return false
    if (indexed) {
        val kind = when (operation) {
            3 -> BlockKind.LINE
            4 -> BlockKind.LINE_CHANGE
            5 -> BlockKind.LINE_DELETE
            else -> return false
        }
        val layer = if (indexedScene && handle > 0L) visibleLayer else 0L
        return appendBlockCopy(input, output, kind, xy, color, null, handle, allowLargeEdit, layer)
    }
    val source = planBytes(input, null, allowLargeEdit) ?: return false
    val bytes = when (operation) {
        3 -> CadEngine.externalLine(source, xy, color)
        4, 5 -> CadEngine.changeExternalLine(source, operation, handle, xy, color, visibleLayer)
        else -> null
    } ?: return false
    stageExternalDrawing(output, bytes, allowLargeEdit)
    val suffix = when (operation) {
        4 -> " EDIT"
        5 -> " DELETE"
        else -> ""
    }
    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccWriter", "ACadRust preserved external LINE$suffix")
    return true
}

internal enum class BlockKind(val code: Int) {
    LINE(0), PEN(1), POLYLINE(2), BOX_ADD(3), LINE_CHANGE(4), LINE_DELETE(5), BOX_CHANGE(6),
    CLOUD_ADD(7), DIMENSION_ADD(8), CLOUD_CHANGE(9), DIMENSION_CHANGE(10),
    TABLE_ADD(11), TABLE_CHANGE(12)
}

private fun appendBlockCopy(
    input: String, output: String, kind: BlockKind, xy: DoubleArray?, color: Int, payload: ByteArray?,
    handle: Long, allowLargeEdit: (Long) -> Boolean,
    visibleLayer: Long = 0L,
): Boolean {
    val broker = DecodeFiles.broker
    val size = broker.size(input)
    val range = DecoderMemory.blockFileRange
    if (size !in range || !allowLargeEdit(size)) return false
    broker.open(input, OsConstants.O_RDONLY).use { src ->
        broker.open(output, OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_EXCL).use { dst ->
            CadEngine.appendBlock(src.fd, dst.fd, xy, color, payload, kind.code, handle, visibleLayer)
        }
    }
    check(broker.size(output) in range)
    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccWriter", "ACadRust verified block-view $kind copy")
    return true
}

internal fun ExternalMarkup.blockKind(): BlockKind? {
    if (payload.size !in 1..MARKUP_PAYLOAD_LIMIT) return null
    // Cloud, dimension and table packets use a leading add, edit or delete code.
    fun operation(add: BlockKind, change: BlockKind) = when (payload[0].toInt()) {
        0 -> add
        1, 2 -> change
        else -> null
    }
    return when (kind) {
        ExternalMarkup.Kind.PEN -> BlockKind.PEN
        ExternalMarkup.Kind.BOX_ADD -> BlockKind.BOX_ADD
        ExternalMarkup.Kind.BOX_CHANGE -> BlockKind.BOX_CHANGE
        ExternalMarkup.Kind.POLYLINE -> BlockKind.POLYLINE
        ExternalMarkup.Kind.CLOUD -> operation(BlockKind.CLOUD_ADD, BlockKind.CLOUD_CHANGE)
        ExternalMarkup.Kind.DIMENSION -> operation(BlockKind.DIMENSION_ADD, BlockKind.DIMENSION_CHANGE)
        ExternalMarkup.Kind.TABLE -> operation(BlockKind.TABLE_ADD, BlockKind.TABLE_CHANGE)
    }
}

internal fun tryExternalMarkup(
    input: String, output: String, command: ExternalMarkup, indexedScene: Boolean, allowLargeEdit: (Long) -> Boolean,
    visibleLayer: Long = 0L,
): Boolean {
    val payload = command.payload
    require(payload.size in 1..MARKUP_PAYLOAD_LIMIT)
    // SourcePath encodes edit and delete as 1 and 2. New paths use 0.
    val layer = if (command.kind == ExternalMarkup.Kind.POLYLINE && payload[0].toInt() in 1..2)
        visibleLayer else 0L
    if (DecoderMemory.blockEdit(DecodeFiles.broker.size(input), indexedScene)) {
        val kind = command.blockKind() ?: return false
        return appendBlockCopy(input, output, kind, null, 0, payload, 0L, allowLargeEdit, layer)
    }
    val source = planBytes(input, null, allowLargeEdit) ?: return false
    val bytes = when (command.kind) {
        ExternalMarkup.Kind.PEN -> CadEngine.externalPens(source, payload)
        ExternalMarkup.Kind.BOX_ADD -> CadEngine.externalBoxes(source, payload, false)
        ExternalMarkup.Kind.BOX_CHANGE -> CadEngine.externalBoxes(source, payload, true)
        ExternalMarkup.Kind.CLOUD -> CadEngine.externalClouds(source, payload)
        ExternalMarkup.Kind.DIMENSION -> CadEngine.externalDimensions(source, payload)
        ExternalMarkup.Kind.TABLE -> CadEngine.externalTables(source, payload)
        ExternalMarkup.Kind.POLYLINE -> CadEngine.externalPaths(source, payload, layer)
    } ?: return false
    stageExternalDrawing(output, bytes, allowLargeEdit)
    val label = when (command.kind) {
        ExternalMarkup.Kind.PEN -> "PEN"
        ExternalMarkup.Kind.BOX_ADD -> "MTEXT"
        ExternalMarkup.Kind.BOX_CHANGE -> if (payload[8].toInt() == 2) "MTEXT DELETE" else "MTEXT EDIT"
        ExternalMarkup.Kind.CLOUD, ExternalMarkup.Kind.DIMENSION, ExternalMarkup.Kind.TABLE,
        ExternalMarkup.Kind.POLYLINE ->
            command.kind.name + when (payload[0].toInt()) {
                1 -> " EDIT"
                2 -> " DELETE"
                else -> ""
            }
    }
    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccWriter", "ACadRust preserved external $label")
    return true
}

private fun stageExternalDrawing(output: String, bytes: ByteArray, allowLargeEdit: (Long) -> Boolean) {
    check(bytes.size.toLong() in 6L..DecoderMemory.EXTERNAL_EDIT_BYTES)
    // A small input may cross the threshold on save. Never fall back after staging.
    check(bytes.size <= DecoderMemory.SMALL_EXTERNAL_BYTES || allowLargeEdit(bytes.size.toLong()))
    val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL
    val fd = DecodeFiles.broker.open(output, flags)
    android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd).use {
        it.write(bytes)
        it.fd.sync()
    }
    val written = checkNotNull(planBytes(output, null, allowLargeEdit))
    check(written.contentEquals(bytes))
}

private fun writeCatalog(output: String, catalog: ByteArray) {
    require(catalog.size in 2..16 * 1024 * 1024)
    val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL
    val fd = DecodeFiles.broker.open(output, flags)
    android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd).use { it.write(catalog) }
}

internal fun writePlanCatalog(input: String, key: String, operation: Int, output: String) {
    val bytes = checkNotNull(planBytes(input, key))
    writeCatalog(output, CadEngine.catalog(bytes, operation))
    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccCatalog", "reader=ACadRust operation=$operation")
}

// Selection only. Unsupported inputs leave the catalog path untouched.
internal fun tryExternalCatalog(
    input: String, output: String, operation: Int, indexedScene: Boolean, allowLargeEdit: (Long) -> Boolean,
): Boolean {
    val kind = when (operation) {
        0 -> "MTEXT+CLOUD"
        3 -> "LINE+DIMENSION"
        7 -> "TABLE"
        8 -> "PEN"
        else -> return false
    }
    val broker = DecodeFiles.broker
    val size = broker.size(input)
    if (DecoderMemory.blockEdit(size, indexedScene)) {
        if (!allowLargeEdit(size)) return false
        broker.open(input, OsConstants.O_RDONLY).use { src ->
            val catalog = when (operation) {
                0 -> CadEngine.blockNoteCatalog(src.fd)
                3 -> CadEngine.blockDraftCatalog(src.fd)
                7 -> CadEngine.blockTableCatalog(src.fd)
                else -> CadEngine.blockPenCatalog(src.fd)
            }
            writeCatalog(output, catalog)
        }
        return true
    }
    val bytes = planBytes(input, null, allowLargeEdit) ?: return false
    val catalog = when (operation) {
        0 -> CadEngine.externalBoxCatalog(bytes)
        3 -> CadEngine.externalLineCatalog(bytes)
        7 -> CadEngine.externalTableCatalog(bytes)
        else -> CadEngine.externalPenCatalog(bytes)
    } ?: return false
    writeCatalog(output, catalog)
    if (!BuildConfig.PRODUCTION) android.util.Log.i("OccCatalog", "reader=ACadRust operation=$operation external=$kind")
    return true
}

internal fun readPlan(input: String, key: String?, reader: IModelPacket?, writer: IModelPacket?,
                      editBudget: IntArray, onReuse: () -> Unit,
                      allowLargeRead: (Boolean) -> Boolean): ByteArray? {
    val bytes = planBytes(input, key, { allowLargeRead(it > DecoderMemory.EXTERNAL_IMPORT_BYTES) }, DecoderMemory.EXTERNAL_VIEW_BYTES) ?: return null
    if (key == null) {
        // Read-only classification happens in the isolated decoder. Never register imports.
        val hash = if (reader != null || writer != null)
            MessageDigest.getInstance("SHA-256").digest(bytes).digestHex() else null
        if (reader != null && hash != null) ModelPackets.read(reader, hash, editBudget)?.let {
            onReuse()
            return it
        }
        val packet = try { CadEngine.importPlan(bytes, editBudget) } catch (_: IllegalArgumentException) { return null }
        if (packet != null && writer != null && hash != null)
            ModelPackets.write(writer, hash, packet, editBudget)
        return packet
    }
    return try {
        CadEngine.simplePlan(bytes)
    } catch (failure: IllegalArgumentException) {
        throw IllegalStateException("DWG okuma hatası", failure)
    }
}
