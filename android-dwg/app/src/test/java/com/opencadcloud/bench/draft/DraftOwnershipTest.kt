package com.opencadcloud.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftOwnershipTest {
    @Test fun onlyNewMarkupConsumesTheCurrentDraft() {
        assertTrue(DraftMutation.MARKUP.consumedFields(123L, null).isEmpty())
        assertTrue(DraftMutation.TEXT.consumedFields(123L, null).isEmpty())
        assertTrue(DraftMutation.TABLE.consumedFields(123L, null).isEmpty())
        assertTrue("note" in DraftMutation.MARKUP.consumedFields(0L, null))
    }

    @Test fun editsOnlyConsumeTheirOwnCommand() {
        val edit = DraftMutation.COMMAND
        assertTrue(edit.consumedFields(123L, 456L).isEmpty())
        assertTrue(edit.consumedFields(0L, 456L).isEmpty())
        assertEquals(listOf("command"), edit.consumedFields(123L, 123L))
        assertEquals(listOf("command"), edit.consumedFields(0L, 0L))
    }
}
