package com.opencadcloud.bench

import android.os.Bundle
import com.opencadcloud.acadrust.CadEngine
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray

internal fun checkLegacyMarkup(cache: File, report: Bundle) {
    fun text(value: String) = checkNotNull(planStandaloneText(
        "${DraftTool.MTEXT.ordinal} 0 7.5 2 10.0 10.0 90.0 40.0\n$value", 2))
    fun boxes(data: ByteArray) = JSONArray(checkNotNull(CadEngine.externalBoxCatalog(data)).decodeToString())
    fun pens(data: ByteArray) = JSONArray(checkNotNull(CadEngine.externalPenCatalog(data)).decodeToString())
    for (version in listOf("AC1015", "AC1018", "AC1021")) {
        val source = File(cache, "markup317/$version-source.dwg")
        check(source.length() in 21L..DecoderMemory.SMALL_EXTERNAL_BYTES)
        val input = source.readBytes()
        fun verify(bytes: ByteArray?): ByteArray {
            val data = checkNotNull(bytes)
            check(data.copyOfRange(0, 6).decodeToString() == version)
            checkNotNull(CadEngine.importPlan(data))
            return data
        }
        val batch = "1 0 1 0 1 3 10 20 30 40 50 60\nPEN 30\n3 0 1 0 1 3 10 30 30 50 50 70\nPENWIDTHS 1.5 3 2"
        val ink = verify(CadEngine.externalPens(input, batch.toByteArray()))
        val strokes = pens(ink)
        check(strokes.length() == 2)
        val first = strokes.getJSONObject(1).getLong("handle")
        val split = "1 $first 1 0 1 3 10 20 30 40 50 60\nERASE_PEN\n" +
            "1 0 1 0 1 2 10 20 20 30\nPEN 30\n1 0 1 0 1 2 40 50 50 60\nPEN 30"
        val cut = verify(CadEngine.externalPens(ink, split.toByteArray()))
        check(pens(cut).length() == 3)
        val plain = verify(CadEngine.externalBoxes(cut, text("Ölçü"), false))
        check(boxes(plain).length() == 0)
        val framed = text("Kat").also { it[1] = 0 }
        val boxed = verify(CadEngine.externalBoxes(plain, framed, false))
        val id = boxes(boxed).getJSONObject(0).getString("handle").toLong(16)
        fun change(delete: Boolean) = checkNotNull(encodePlanBoxChange(
            id, delete, doubleArrayOf(10.0, 10.0, 80.0, 30.0), 2, "Ölçü 2"))
        val edited = verify(CadEngine.externalBoxes(boxed, change(false), true))
        val removed = verify(CadEngine.externalBoxes(edited, change(true), true))
        check(boxes(removed).length() == 0 && pens(removed).length() == 3)
        check(source.readBytes().contentEquals(input))
        report.putString(version, MessageDigest.getInstance("SHA-256").digest(removed)
            .joinToString("") { "%02x".format(it) })
    }
}

// The host supplies the same binary commands used for the independent DWG
// checks. Compare the complete sequence, including edits before deletion.
internal fun checkLegacyGroups(cache: File, report: Bundle) {
    val dir = File(cache, "legacy-groups")
    for (version in listOf("AC1015", "AC1018", "AC1021")) {
        val source = File(dir, "$version-source.dwg")
        check(source.length() in 21L..DecoderMemory.SMALL_EXTERNAL_BYTES)
        val input = source.readBytes()
        val digest = MessageDigest.getInstance("SHA-256")
        for (kind in listOf("cloud", "dimension", "table")) {
            var data = input
            for (op in 0..2) {
                val command = File(dir, "$version-$kind-$op.bin")
                check(command.length() in 1L..32778L)
                val packet = command.readBytes()
                check(packet.first().toInt() == op)
                val action = externalMarkup(version, data.size.toLong(), null, null, null, null,
                    cloud = packet.takeIf { kind == "cloud" },
                    dimension = packet.takeIf { kind == "dimension" },
                    table = packet.takeIf { kind == "table" })
                data = checkNotNull(when (checkNotNull(action).kind) {
                    ExternalMarkup.Kind.CLOUD -> CadEngine.externalClouds(data, action.payload)
                    ExternalMarkup.Kind.DIMENSION -> CadEngine.externalDimensions(data, action.payload)
                    ExternalMarkup.Kind.TABLE -> CadEngine.externalTables(data, action.payload)
                    else -> error("Unexpected command")
                })
                check(data.copyOfRange(0, 6).decodeToString() == version)
                checkNotNull(CadEngine.importPlan(data))
                val catalog = when (kind) {
                    "cloud" -> CadEngine.externalBoxCatalog(data)
                    "dimension" -> CadEngine.externalLineCatalog(data)
                    else -> CadEngine.externalTableCatalog(data)
                }
                val rows = JSONArray(checkNotNull(catalog).decodeToString())
                if (op != 2) check(rows.length() > 0)
                digest.update(data)
            }
        }
        check(source.readBytes().contentEquals(input))
        report.putString(version, digest.digest().joinToString("") { "%02x".format(it) })
    }
}
