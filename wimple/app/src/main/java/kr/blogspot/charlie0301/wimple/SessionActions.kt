package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.content.Intent
import android.webkit.CookieManager
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import kr.blogspot.charlie0301.wimple.impl.BankNotifications
import kr.blogspot.charlie0301.wimple.impl.ClassificationBackupManager
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.ShadowMode
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler

/**
 * The session changes the settings screen offers. Each returns the intent that restarts
 * the app at the splash screen; the caller starts it and finishes its own activity.
 */
object SessionActions {

    /**
     * Logs the user out and wipes everything the account left on the device, so the next
     * account starts from the XML-declared defaults. The terms agreement is kept: it is
     * about this install, not the account.
     */
    fun logout(ctx: Context): Intent {
        val wimple = WimpleImpl.getInstance()
        val appContext = ctx.applicationContext

        // The learned classification data is wiped below. Write its backup first (only
        // when backups are on and there is data), while the user id is still known: a
        // backup carries its owner, so the next account can't restore it by mistake.
        ClassificationBackupManager.backupBeforeWipe(appContext)
        wimple.cleanAuth()
        wimple.clearAllDBRecords()

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.removeAllCookies(null)
        cookieManager.flush()

        appContext.deleteDatabase("webview.db")
        appContext.deleteDatabase("webviewCache.db")
        // The login page's local storage is the old account's too.
        try {
            android.webkit.WebStorage.getInstance().deleteAllData()
        } catch (e: RuntimeException) {
            // No WebView on this phone (being updated): nothing was stored either.
        }

        // Wipe ALL user preferences so the next account starts at the XML-declared
        // defaults. Selective clears (the old biometric-only path) leak per-account state
        // into the next session, most notably pref_bankNotiEnable (forward) /
        // pref_bankNotiApps, which would keep capturing notifications under the previous
        // user's setup.
        // The display mode belongs to the phone's owner, not to the account.
        val themeMode = ThemeMode.current(appContext)
        PreferenceManager.getDefaultSharedPreferences(appContext).edit().clear()
            .putString(ThemeMode.KEY, themeMode)
            .putBoolean(SettingsFragment.KEY_FLOATING_BUTTON_MOVED, true).apply()
        // Re-seed XML defaultValue declarations across every settings sub-screen
        // (bank-noti threshold/sort/toast, monthly-item count, financial-state
        // auto-refresh, floating button rotation, …) so the new session reads
        // documented defaults rather than each call site's hard-coded fallback.
        PreferenceManager.setDefaultValues(appContext, R.xml.settings_general, true)
        PreferenceManager.setDefaultValues(appContext, R.xml.settings_bank_noti, true)
        PreferenceManager.setDefaultValues(appContext, R.xml.settings_entry, true)
        PreferenceManager.setDefaultValues(appContext, R.xml.settings_financial_state, true)
        PreferenceManager.setDefaultValues(appContext, R.xml.settings_income_expense, true)

        BankNotifications.clear(appContext)
        // Wipe every local user-specific store so prior-user data doesn't leak into the
        // next account. The default-prefs clear above already drops the dev unlock flag
        // and review-queue toggle; the stores below live in their own files (review
        // queue / AI log SharedPreferences, plus two SQLite DBs for the mapping cache and
        // extraction shots) and need explicit cleanup.
        LocalReviewQueue.clear(appContext)
        AiClassificationLog.clear(appContext)
        MerchantMappingDBHandler.clearAll(appContext)
        ExtractionExampleDBHandler(appContext).clear()
        ShadowMode.clear(appContext)
        // The home-screen widget must not go on showing this account's month.
        MonthlySummaryWidgetProvider.onSessionChanged(appContext)

        return SplashScreenActivity.authAgainIntent(appContext)
    }

    /** Makes [sectionId] the working section and drops the caches of the previous one. */
    fun switchSection(ctx: Context, sectionId: String, sectionName: String): Intent {
        val wimple = WimpleImpl.getInstance()
        val appContext = ctx.applicationContext

        // What was learned belongs to the ledger it was learned in: the mappings stay in
        // that ledger's own store (named here, while it is still the working one), and the
        // suggestions worked out for the waiting notifications are dropped, since they
        // name the old ledger's accounts.
        val previous = MerchantMappingDBHandler.workingSection(appContext)
        MerchantMappingDBHandler.storeName(appContext)
        if (previous != sectionId) {
            LocalReviewQueue.resetAllClassifications(appContext)
            ShadowMode.clear(appContext)
        }

        wimple.defaultSectionID = sectionId
        wimple.defaultSectionName = sectionName
        wimple.clearAllDBRecords()

        appContext.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE).edit()
            .putString("section_id", sectionId)
            .putString("section_name", sectionName)
            .apply()
        MonthlySummaryWidgetProvider.onSessionChanged(appContext)

        return Intent(appContext, SplashScreenActivity::class.java)
    }
}
