package kr.blogspot.charlie0301.wimple

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager

/** Light, dark or as the system: the user's choice under 설정 > 일반 > 화면 모드. */
object ThemeMode {

    const val KEY = "pref_themeMode"
    const val SYSTEM = "system"
    const val LIGHT = "light"
    const val DARK = "dark"

    fun current(context: Context): String =
        PreferenceManager.getDefaultSharedPreferences(context).getString(KEY, null) ?: SYSTEM

    /** Applies [mode]; screens that are open are redrawn in it. */
    fun apply(mode: String) = AppCompatDelegate.setDefaultNightMode(
        when (mode) {
            LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
    )
}
