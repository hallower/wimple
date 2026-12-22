package kr.blogspot.charlie0301.wimple

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The date of the entry form, "12-22 화", on narrow phones. It was broken into "12-", "22"
 * and "화" and cut off on a 384 dp wide phone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EntryFormDateLayoutTest {

    private fun dateLines(text: String = "12-22 화"): List<String> = dateLines(1) { it.text = text }

    /** The form takes one of [panes] equal parts of the screen's width. */
    private fun dateLines(panes: Int, fill: (TextView) -> Unit): List<String> {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_NoActionBar)
        val root = LayoutInflater.from(context).inflate(R.layout.fragment_transaction_insert_tab, null)
        val date = root.findViewById<TextView>(R.id.insert_date)
        fill(date)
        val dm = context.resources.displayMetrics
        repeat(2) { // auto-size settles on the pass after the first layout
            root.measure(
                View.MeasureSpec.makeMeasureSpec(dm.widthPixels / panes, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, dm.widthPixels / panes, dm.heightPixels)
        }
        val layout = date.layout
        return (0 until layout.lineCount).map {
            layout.text.substring(layout.getLineStart(it), layout.getLineEnd(it)).trim()
        }
    }

    /** Beside the list the field is narrower still: the weekday was cut off under a year. */
    @Test
    @Config(qualifiers = "ko-sw640dp-w640dp-h1422dp-270dpi")
    fun besideTheList_noPartOfTheDayIsCutOff() {
        val picker = kr.blogspot.charlie0301.wimple.widget.DatePickerFragment()
        fun of(year: Int) = dateLines(2) {
            picker.setTextViewWidget(it)
            picker.setDate(java.util.GregorianCalendar(year, 9, 10, 12, 0).timeInMillis)
        }
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val old = of(thisYear - 1)
        assertEquals(3, old.size)
        assertEquals(listOf("${thisYear - 1}", "10-10"), old.take(2))
        val now = of(thisYear)
        assertEquals(2, now.size)
        assertEquals("10-10", now[0])
    }

    @Test
    @Config(qualifiers = "w384dp-h853dp-450dpi")
    fun at384dp_theDayStaysOnOneLine() = assertEquals(listOf("12-22", "화"), dateLines())

    /** A day of another year has the year over it, and is not broken up either. */
    @Test
    @Config(qualifiers = "w384dp-h853dp-450dpi")
    fun at384dp_aDayOfAnotherYear() = assertEquals(listOf("2025", "10-10 금"), dateLines("2025\n10-10 금"))

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun at360dp_aDayOfAnotherYear() = assertEquals(listOf("2025", "10-10 금"), dateLines("2025\n10-10 금"))

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun at360dp_theDayStaysOnOneLine() = assertEquals(listOf("12-22", "화"), dateLines())
}
