package kr.blogspot.charlie0301.wimple

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The app picker on a phone with no bank app: it used to open on a blank page. */
@RunWith(RobolectricTestRunner::class)
class BankAppPickerEmptyTest {

    private fun installApp(pkg: String) {
        val pm = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        val main = ComponentName(pkg, "$pkg.Main")
        pm.addActivityIfNotPresent(main)
        pm.addIntentFilterForActivity(main, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
    }

    @Test
    fun withoutABankApp_itSaysSo_andSearchingStillFindsOtherApps() {
        val app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        installApp("com.example.notes")
        val activity = Robolectric.buildActivity(
            BankAppPickerActivity::class.java,
            Intent(app, BankAppPickerActivity::class.java).putExtra(BankAppPickerActivity.EXTRA_FINANCE_FILTER, true)
        ).setup().get()
        drainUntil { activity.findViewById<View>(R.id.loading_container).visibility == View.GONE }

        val empty = activity.findViewById<TextView>(R.id.picker_empty)
        assertEquals(View.VISIBLE, empty.visibility)
        assertEquals(app.getString(R.string.bank_noti_picker_empty_finance), empty.text.toString())

        activity.findViewById<EditText>(R.id.search_box).setText("notes")
        idleMain()
        assertEquals(View.GONE, empty.visibility)
        assertEquals(1, activity.findViewById<ListView>(R.id.app_list).adapter.count)

        activity.findViewById<EditText>(R.id.search_box).setText("zzz")
        idleMain()
        assertEquals(app.getString(R.string.bank_noti_picker_empty_search), empty.text.toString())
        assertEquals(View.VISIBLE, empty.visibility)
    }
}
