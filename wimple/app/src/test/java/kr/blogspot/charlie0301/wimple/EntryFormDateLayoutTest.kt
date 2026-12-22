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

    private fun dateLines(): List<String> {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_NoActionBar)
        val root = LayoutInflater.from(context).inflate(R.layout.fragment_transaction_insert_tab, null)
        val date = root.findViewById<TextView>(R.id.insert_date)
        date.text = "12-22 화"
        val dm = context.resources.displayMetrics
        repeat(2) { // auto-size settles on the pass after the first layout
            root.measure(
                View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, dm.widthPixels, dm.heightPixels)
        }
        val layout = date.layout
        return (0 until layout.lineCount).map {
            layout.text.substring(layout.getLineStart(it), layout.getLineEnd(it)).trim()
        }
    }

    @Test
    @Config(qualifiers = "w384dp-h853dp-450dpi")
    fun at384dp_theDayStaysOnOneLine() = assertEquals(listOf("12-22", "화"), dateLines())

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun at360dp_theDayStaysOnOneLine() = assertEquals(listOf("12-22", "화"), dateLines())
}
