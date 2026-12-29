package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class CoordinateExportTest {
    private val rows = listOf(listOf("1","485123.1250","4512345.6789"),listOf("2","-1.2500","0.0000"))
    private val export = CoordinateExport(rows)

    @Test fun ncnUsesEastNorthOrderZeroHeightAndNoHeader() {
        assertEquals("1 485123.1250 4512345.6789 0.0000\r\n2 -1.2500 0.0000 0.0000\r\n", export.ncn())
        assertTrue(export.ncn().all { it.code < 128 })
    }

    @Test fun textAndMessagesRetainOrderAndPrecision() {
        assertEquals("No\tX\tY\r\n1\t485123.1250\t4512345.6789\r\n2\t-1.2500\t0.0000", export.text())
        val plain = export.message()
        assertEquals(1,plain.lines().map { it.indexOfLast { c -> c=='|' } }.distinct().size)
        assertTrue(plain.contains("485123.1250 | 4512345.6789"))
    }

    @Test fun heightsStayInDrawingUnitsAcrossDraftAndExports() {
        val points = listOf(MeasurePoint(.25, .5, -2.125), MeasurePoint(0.0, .1))
        assertEquals(points, DraftSession.points(DraftSession.points(points)))
        val binding = DraftBinding("test","version","10:20:100")
        val table = CoordinateTable(binding,MeasurePoint(.0,.0),.01,points,hasZ=true)
        assertTrue(table.payload(binding).endsWith("\n-2.125 -"))
        val xyz = CoordinateExport(listOf(rows.first()+"-2.1250",rows.last()+"—"))
        assertTrue(xyz.text().startsWith("No\tX\tY\tZ"))
        assertTrue(xyz.message().contains("-2.1250"))
        assertEquals("1 485123.1250 4512345.6789 -2.1250\r\n2 -1.2500 0.0000 0.0000\r\n",xyz.ncn())
    }

    @Test fun nativeSnapElevationIsNotRoundedToFloat() {
        val file = java.io.File.createTempFile("points",".snap")
        try {
            val data = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.nativeOrder())
            data.put("XYZ1".toByteArray()).putFloat(.25f).putFloat(.5f).putInt(0).putDouble(30123.123456)
            file.writeBytes(data.array())
            val hit = SnapIndex.read(file).nearest(MeasurePoint(.25,.5),.01)
            assertEquals(30123.123456,hit!!.z!!,0.0)
        } finally { file.delete() }
    }

    @Test fun lensStaysAboveOrBesideTarget() {
        for (x in 0..400 step 5) for (y in 0..800 step 5) {
            val at = placeLens(400f,800f,148f,androidx.compose.ui.geometry.Offset(x.toFloat(),y.toFloat()),8f,32f)!!
            if (y>=188) assertTrue(at.y+148<=y-32)
            else assertTrue(at.x+148<=x-32 || at.x>=x+32)
        }
    }

    @Test fun fullScheduleAndInvalidCoordinates() {
        val max = CoordinateExport(List(255) { listOf((it+1).toString(), "100.0000", "5.0000") })
        assertEquals(255,max.ncn().trimEnd().lines().size)
        assertTrue(max.text().endsWith("255\t100.0000\t5.0000"))
        assertThrows(IllegalArgumentException::class.java) { CoordinateExport(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { CoordinateExport(listOf(listOf("1","NaN","0"))) }
    }
}
