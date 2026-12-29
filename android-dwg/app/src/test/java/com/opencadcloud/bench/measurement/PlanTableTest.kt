package com.opencadcloud.bench

import org.junit.Assert.*
import org.junit.Test

class PlanTableTest {
    private val source = DraftBinding("drawing", "v1", "500000:4500000:100")
    private val table = CoordinateTable(
        source, MeasurePoint(-1.0, 1.0), .02,
        listOf(MeasurePoint(.125, -.5, -3.25), MeasurePoint(-.25, .5)),
    )
    private val handle = 0x0102030405060708L

    private fun encode(t: CoordinateTable) = encodePlanTable(t.payload(source), 7, t.handle, t.delete)

    @Test fun externalXyAndXyzTablesKeepTheTrustedAddEditAndDeletePackets() {
        for (hasZ in listOf(false, true)) {
            val add = table.copy(hasZ = hasZ)
            val edit = add.copy(handle = handle)
            for ((op, item) in listOf(add, edit, edit.copy(delete = true)).withIndex()) {
                val payload = requireNotNull(encode(item))
                val indexed = ExternalMarkup(ExternalMarkup.Kind.TABLE, payload)
                assertTrue(validBlockCommand(indexed, null))
                assertEquals(if (op == 0) BlockKind.TABLE_ADD else BlockKind.TABLE_CHANGE, indexed.blockKind())
                for ((version, limit) in listOf("AC1015" to 4194304L, "AC1018" to 4194304L,
                    "AC1021" to 4194304L, "AC1024" to 4194304L, "AC1027" to 4194304L, "AC1032" to 4194304L)) {
                    val command = requireNotNull(
                        externalMarkup(version, limit, null, null, null, null, table = payload)
                    )
                    assertEquals(ExternalMarkup.Kind.TABLE, command.kind)
                    assertSame(payload, command.payload)
                    assertEquals(op, command.payload[0].toInt())
                }
            }
        }
        val payload = requireNotNull(encode(table))
        assertNull(externalMarkup("AC1032", 8192, "verified", null, null, null, table = payload))
        assertNull(externalMarkup("AC1021", 4194305, null, null, null, null, table = payload))
        assertNull(externalMarkup("AC1032", 4_194_305, null, null, null, null, table = payload))
        assertNull(externalMarkup("AC1032", 8192, null, null, null, null, dimension = payload, table = payload))
    }

    @Test fun externalTableCatalogPreservesInsertIdentityAndMissingElevations() {
        val entries = coordinateCatalog(
            """[{"handle":"AF","kind":7,"closed":1,"color":7,"height":2,
                "points":[[499900,4500100],[500012.5,4499950,-3.25],[499975,4500050]]},
                {"handle":"4D","kind":7,"closed":0,"color":7,"height":2,
                "points":[[499900,4500100],[500012.5,4499950],[499975,4500050]]}]""",
            source,
        )
        assertEquals(listOf(0xAFL, 0x4DL), entries.map { it.handle })
        assertEquals(listOf(true, false), entries.map { it.hasZ })
        assertEquals(-3.25, requireNotNull(entries[0].rows[0].z), 0.0)
        assertNull(entries[0].rows[1].z)
        assertTrue(entries[1].rows.all { it.z == null })
        for (entry in entries) {
            val expected = table.copy(handle = entry.handle, hasZ = entry.hasZ)
            assertArrayEquals(requireNotNull(encode(expected)), encode(entry))
            assertArrayEquals(requireNotNull(encode(expected.copy(delete = true))), encode(entry.copy(delete = true)))
        }
    }

    @Test fun visibilityUsesTheActualLayerWhenAvailable() {
        val named = setOf("opencadcloud-coordinate")
        val placed = table.copy(layerHandle = "123")
        assertFalse(placed.visibleOn(setOf("123"), emptySet()))
        assertTrue(placed.visibleOn(setOf("456"), named))
        assertFalse(table.visibleOn(emptySet(), named))
        assertTrue(table.visibleOn(setOf("123"), emptySet()))
    }

    @Test fun addIncludesKindAndTrailingLineFeed() {
        val expected = "7 0 2.0 3 499900.0 4500100.0 500012.5 4499950.0 499975.0 4500050.0\n"
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 7) + expected.toByteArray(), encode(table))
    }

    @Test fun editCarriesInsertHandleAndUnscaledElevations() {
        val edited = table.copy(handle = handle, hasZ = true)
        val expected = "7 1 2.0 3 499900.0 4500100.0 500012.5 4499950.0 499975.0 4500050.0\n-3.25 -"
        assertArrayEquals(byteArrayOf(1, 8, 7, 6, 5, 4, 3, 2, 1, 7) + expected.toByteArray(), encode(edited))
    }

    @Test fun deleteRequiresTheOriginalTableButOmitsItsBody() {
        for (z in listOf(false, true)) {
            val saved = table.copy(handle = handle, hasZ = z)
            val removal = saved.copy(delete = true)
            assertEquals(saved.payload(source), removal.payload(source))
            assertArrayEquals(byteArrayOf(2, 8, 7, 6, 5, 4, 3, 2, 1, 7), encode(removal))
        }
        assertNull(encode(table.copy(delete = true)))
        assertNull(encode(table.copy(handle = -1)))
        assertNull(encodePlanTable(table.payload(source), 1, handle, false))
    }

    @Test fun acceptOneThrough255RowsIncludingMissingZ() {
        for (count in listOf(1, 255)) {
            val t = table.copy(rows = List(count) { table.origin })
            assertNotNull(encode(t))
            assertNotNull(encode(t.copy(hasZ = true)))
        }
    }

    @Test fun malformedOrUnrelatedCommandsAreNeverConvertedEvenOnDelete() {
        for (bad in listOf(
            "", "0 0 1 2 0 0 1 2\n", "7 0 1 2 0 0 1 2", "7 2 1 2 0 0 1 2\n",
            "7 0 0 2 0 0 1 2\n", "7 0 NaN 2 0 0 1 2\n", "7 0 1 1 0 0\n",
            "7 0 1 3 0 0 1 2\n", "7 0 1 2 0 0 1 2\nPEN 30", "7 0 1 2 0 0 1 2\n\n",
            "7 1 1 2 0 0 1 2\n", "7 1 1 2 0 0 1 2\n- 3", "7 1 1 2 0 0 1 2\nNaN",
            "7 0 1 2 0 0 1 1e9\n", "7 0 1 2 1e8 0 1 2\n", "7 1 1 2 0 0 1 2\n1e9",
            "7 0 1 257" + " 0 0".repeat(257) + "\n"
        )) {
            assertNull(encodePlanTable(bad, 7, 0, false))
            assertNull(encodePlanTable(bad, 7, handle, true))
        }
    }
}
