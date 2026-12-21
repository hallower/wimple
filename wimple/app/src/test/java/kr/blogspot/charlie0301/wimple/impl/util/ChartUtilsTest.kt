package kr.blogspot.charlie0301.wimple.impl.util

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The pie's slices: every amount is in the pie, so each share on show is its real share. */
@RunWith(RobolectricTestRunner::class)
class ChartUtilsTest {

    private fun slices(vararg pairs: Pair<String, Double>) =
        ChartUtils.slices(
            pairs.map { it.second }.toDoubleArray(),
            pairs.map { it.first }.toTypedArray(),
            pairs.maxOf { it.second },
            "기타"
        ).map { it.label to it.value.toDouble() }

    @Test
    fun severalSmallSlices_areDrawnAsOneOtherSlice_andNothingGoesMissing() {
        val s = slices("식비" to 1000.0, "교통" to 500.0, "통신" to 60.0, "도서" to 40.0)
        assertEquals(listOf("식비" to 1000.0, "교통" to 500.0, "기타" to 100.0), s)
        assertEquals(1600.0, s.sumOf { it.second }, 0.0)
    }

    @Test
    fun aSingleSmallSlice_keepsItsOwnName() {
        // Saving against debt: a small debt is still the debt, not "other".
        assertEquals(listOf("자산" to 1000.0, "부채" to 50.0), slices("자산" to 1000.0, "부채" to 50.0))
    }

    @Test
    fun zeroAndNegativeAmounts_areNoSlice() {
        assertEquals(listOf("식비" to 1000.0, "교통" to 300.0),
            slices("식비" to 1000.0, "환불" to -200.0, "교통" to 300.0, "빈칸" to 0.0))
    }
}
