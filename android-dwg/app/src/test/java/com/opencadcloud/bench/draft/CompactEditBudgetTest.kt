package com.opencadcloud.bench

import com.opencadcloud.bench.ExternalMarkup.Kind
import org.junit.Assert.*
import org.junit.Test

class CompactEditBudgetTest {
    private val budget = CompactEditBudget(1, 1, 1, false, 3, 2)
    private fun batch(n: Int) = List(n) { MarkupWrite(doubleArrayOf(), "", 1) }
    private fun over(kind: Kind, n: Int, note: String = "") =
        budget.exceeded(kind, 0, false, batch(n), note)

    @Test fun newRecordsCountTheWholeCommand() {
        assertFalse(over(Kind.PEN, 1))
        assertTrue(over(Kind.PEN, 3))
        assertFalse(over(Kind.BOX_ADD, 0))
        assertTrue(over(Kind.BOX_ADD, 2))
        assertFalse(over(Kind.CLOUD, 0))
        assertTrue(over(Kind.CLOUD, 2))
        assertTrue(over(Kind.DIMENSION, 0))
        assertFalse(over(Kind.TABLE, 0, "7 0 1 3 0 0 1 1 2 2\n"))
        assertTrue(over(Kind.TABLE, 0, "7 1 1 3 0 0 1 1 2 2\n1 2"))
    }

    @Test fun replacementsKeepTheEditorThatVerifiedTheSource() {
        val strokes = batch(2) + MarkupWrite(doubleArrayOf(), "ERASE_PEN", 1, 42)
        assertFalse(budget.exceeded(Kind.PEN, 0, false, strokes, ""))
        assertFalse(budget.exceeded(Kind.DIMENSION, 42, false, emptyList(), ""))
        assertFalse(budget.exceeded(Kind.TABLE, 42, true, emptyList(), ""))
    }
}
