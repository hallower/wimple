package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ThemeModeTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() = ThemeMode.apply(ThemeMode.SYSTEM)

    private fun choose(mode: String) {
        PreferenceManager.getDefaultSharedPreferences(app).edit().putString(ThemeMode.KEY, mode).commit()
    }

    @Test
    fun withoutAChoice_theSystemDecides() {
        WimpleApplication::class.java.cast(app)!!.onCreate()
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.getDefaultNightMode())
    }

    @Test
    fun theChoice_isAppliedWhenTheAppStarts() {
        choose(ThemeMode.DARK)
        app.onCreate()
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        choose(ThemeMode.LIGHT)
        app.onCreate()
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
    }

    /** Logging out clears every setting of the account; the display mode is not one of them. */
    @Test
    fun loggingOut_keepsTheDisplayMode() {
        choose(ThemeMode.DARK)
        SessionActions.logout(app)
        assertEquals(ThemeMode.DARK, ThemeMode.current(app))
    }
}
