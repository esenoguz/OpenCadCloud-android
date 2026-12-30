package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class CoordinateImportTest {
    private val frame = listOf(100.0, 200.0, 10.0)
    private fun rows(text: String) = CoordinateImport.parse(text, frame, 0).single().rows
    private val source = listOf(listOf("1","102.5000","205.0000","-2.1250"), listOf("2","105.0000","200.0000","—"))

    @Test fun ncnUsesEastNorthOrderAndKeepsExplicitZeroElevation() {
        val points = rows(CoordinateExport(source).ncn()).map { it.point }
        assertEquals(listOf(MeasurePoint(.25, .5, -2.125), MeasurePoint(.5, .0, .0)), points)
        val row = rows("P17   102,5   205,0").single()
        assertEquals("P17", row.sourceNo)
        assertEquals(MeasurePoint(.25, .5, null), row.point)
    }

    @Test fun tabExportRoundTripsUnknownHeightAndReorderedCsvAxes() {
        val points = rows(CoordinateExport(source).text())
        assertEquals(listOf(MeasurePoint(.25, .5, -2.125), MeasurePoint(.5, .0)), points.map { it.point })
        val csv = "\uFEFFNo;Y;X;Kot\r\n\"P;1\";205;102,5;-2,125\r\nP2;200;105;\r\n"
        val imported = CoordinateImport.read(csv.byteInputStream(), frame, 0).single().rows
        assertEquals("P;1", imported.first().sourceNo)
        assertEquals(points.map { it.point }, imported.map { it.point })
        assertEquals(MeasurePoint(.25, .5), rows("102.5, 205").single().point)
        assertEquals(MeasurePoint(.25, .5, 0.0), rows("x,y,z\n102.5,205,0").single().point)
    }

    @Test fun namesFollowDuplicateRowsAcrossReorderAndDraftRecovery() {
        val imported = rows("Nokta Adı;X;Y;Z\nA-17;102.5;205;0\nB-07;102.5;205;")
        val names = listOf<String?>(null) + imported.map { it.sourceNo }
        val saved = org.json.JSONObject().putPointNames(names.moveCoordinate(2, 0))
        assertEquals(listOf("B-07", null, "A-17"), org.json.JSONObject(saved.toString()).pointNames(3))
        assertEquals(0.0, imported.first().point.z!!, 0.0)
        assertNull(imported.last().point.z)
    }

    @Test fun ambiguousUnlabeledCsvRequiresLayoutSelection() {
        val options = CoordinateImport.parse("1,102.5,205", frame, 0)
        assertEquals(2, options.size)
        assertEquals(MeasurePoint(.25, .5), options[0].rows.single().point)
        assertEquals(MeasurePoint(-9.9, -9.75, 205.0), options[1].rows.single().point)
    }

    @Test fun rejectWholeBatchOnMalformedRowsAndReportPhysicalLine() {
        val error = assertThrows(CoordinateImport.InvalidRow::class.java) {
            rows("X,Y,Z\n100,200,0\n\n101,201,NaN")
        }
        assertEquals(4, error.line)
        for (text in listOf("", "X,Y", "No,X,Y\nA,100,", "X,Y\n100,Infinity", "1 12 13 -1e999",
            "No,X,Y\n\"broken,101,201", "X,Y\n101,201,42", "1 10000000000000 200 123",
            "X,X,Y\n1,2,3")) {
            assertThrows(IllegalArgumentException::class.java) { rows(text) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CoordinateImport.parse("1,2", listOf(0.0, 0.0, 0.0), 0)
        }
    }

    @Test fun previewRespectsExistingRowsAndBoundedStream() {
        val before = listOf(MeasurePoint(.25, .5, 9.0))
        val batch = "1 100 200 120\n".repeat(254)
        val preview = CoordinateImport.parse(batch, frame, before.size).single()
        val appended = before + preview.rows.map { it.point }
        assertEquals(1, before.size)
        assertEquals(before.single(), appended.first())
        assertEquals(255, appended.size)
        assertEquals(MeasurePoint(0.0, 0.0, 120.0), appended.last())
        assertThrows(CoordinateImport.TooManyRows::class.java) { CoordinateImport.parse(batch, frame, 2) }
        assertThrows(CoordinateImport.FileTooLarge::class.java) {
            CoordinateImport.read(ByteArray(CoordinateImport.MAX_BYTES + 1).inputStream(), frame, 0)
        }
    }
}
