package kr.blogspot.charlie0301.wimple.impl.util

import android.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import kr.blogspot.charlie0301.wimple.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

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

    /**
     * Seventeen spending items of about the same size: none was a tenth of the largest or
     * less, so all seventeen were drawn and their names lay on top of each other.
     */
    @Test
    fun manySlicesOfAboutTheSameSize_areCutDownToTheLargest_andNothingGoesMissing() {
        val s = slices("가" to 150.0, "나" to 70.0, "다" to 140.0, "라" to 60.0, "마" to 120.0, "바" to 50.0,
            "사" to 110.0, "아" to 40.0, "자" to 75.0, "차" to 74.0, "카" to 30.0)
        assertEquals(listOf("가" to 150.0, "다" to 140.0, "마" to 120.0, "사" to 110.0, "자" to 75.0, "차" to 74.0,
            "기타" to 250.0), s)
        assertEquals(919.0, s.sumOf { it.second }, 0.0)
    }

    @Test
    fun oneSliceTooMany_keepsItsOwnName() {
        val s = slices("가" to 7.0, "나" to 6.0, "다" to 5.0, "라" to 4.0, "마" to 3.0, "바" to 2.0, "사" to 1.5)
        assertEquals(7, s.size)
        assertEquals("사" to 1.5, s.last())
    }

    @Test
    fun aSingleSmallSlice_keepsItsOwnName() {
        // Saving against debt: a small debt is still the debt, not "other".
        assertEquals(listOf("자산" to 1000.0, "부채" to 50.0), slices("자산" to 1000.0, "부채" to 50.0))
    }

    private fun chart(vararg pairs: Pair<String, Double>) = ChartUtils.makeChart(
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_NoActionBar),
        pairs.map { it.second }.toDoubleArray(), pairs.map { it.first }.toTypedArray(), pairs.maxOf { it.second })

    /** Names lay across the edges of narrow slices and on top of each other. */
    @Test
    fun namesAndShares_areInTheLegend_notOnTheSlices() {
        val c = chart("식비" to 700.0, "교통" to 280.0, "통신" to 20.0)
        assertFalse(c.isDrawEntryLabelsEnabled)
        assertEquals(listOf("식비 70%", "교통 28%", "통신 2%"), c.legend.entries.map { it.label })
        assertEquals("식비 70%, 교통 28%, 통신 2%", c.contentDescription.toString())
        val f = c.data.dataSet.valueFormatter
        assertEquals("70%", f.getFormattedValue(70f, null, 0, null))
        assertEquals("too narrow for a text", "", f.getFormattedValue(2f, null, 0, null))
    }

    @Test
    fun everySlice_hasItsOwnColour_andAReadableShare() {
        val c = chart("가" to 7.0, "나" to 6.0, "다" to 5.0, "라" to 4.0, "마" to 3.0, "바" to 2.0, "사" to 1.0, "아" to 1.0)
        val set = c.data.dataSet
        assertEquals(7, set.entryCount)
        assertEquals(7, set.colors.toSet().size)
        for (i in 0 until 7) {
            val ratio = ColorUtils.calculateContrast(set.getValueTextColor(i), set.getColor(i))
            assertTrue("slice $i: $ratio", ratio >= 4.0)
        }
    }

    @Test
    fun aShareThatIsThere_isNeverShownAsZero() {
        assertEquals("<1%", ChartUtils.shareText(0.2))
        assertEquals("1%", ChartUtils.shareText(0.5))
        assertEquals("38%", ChartUtils.shareText(38.4))
    }

    @Test
    fun zeroAndNegativeAmounts_areNoSlice() {
        assertEquals(listOf("식비" to 1000.0, "교통" to 300.0),
            slices("식비" to 1000.0, "환불" to -200.0, "교통" to 300.0, "빈칸" to 0.0))
    }
}
