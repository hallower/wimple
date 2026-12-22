package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.preference.CheckBoxPreference
import androidx.preference.PreferenceManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/** Turning bank-notification forwarding on, in its settings. */
@RunWith(RobolectricTestRunner::class)
class BankNotificationSettingsTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(app)

    @Before
    fun setUp() {
        prefs.edit().clear()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_INFO_SHOWN, true)
            .commit()
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners",
            "${app.packageName}/${BankNotificationListener::class.java.name}")
        ShadowDialog.reset()
    }

    @After
    fun tearDown() {
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        prefs.edit().clear().commit()
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun openSettings(): CheckBoxPreference {
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val fragment = BankNotificationSettingsFragment()
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        idleMain()
        return fragment.findPreference(BankNotificationListener.KEY_BANK_NOTI_FORWARD)!!
    }

    /** What a tap does: ask the listener, and flip only if it agrees. */
    private fun tap(pref: CheckBoxPreference) {
        val wanted = !pref.isChecked
        if (pref.callChangeListener(wanted)) pref.isChecked = wanted
        idleMain()
    }

    @Test
    fun withClassificationOn_forwardingWarnsOfDoubleEntries_beforeItTurnsOn() {
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, true).commit()
        val pref = openSettings()

        tap(pref)
        assertFalse("not before the user agrees", pref.isChecked)
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)

        (dialog as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
        assertTrue(pref.isChecked)
    }

    @Test
    fun withClassificationOn_aCancelledWarning_leavesForwardingOff() {
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, true).commit()
        val pref = openSettings()

        tap(pref)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleMain()
        assertFalse(pref.isChecked)
        assertFalse(prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, false))
    }

    @Test
    fun withClassificationOff_forwardingTurnsOnAtOnce() {
        val pref = openSettings()

        tap(pref)
        assertTrue(pref.isChecked)
        assertNull(ShadowDialog.getLatestDialog())
    }
}
