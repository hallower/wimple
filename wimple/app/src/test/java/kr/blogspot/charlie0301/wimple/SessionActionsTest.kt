package kr.blogspot.charlie0301.wimple

import android.app.Application
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.authPrefs
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Logout and section switching from the settings screen. */
@RunWith(RobolectricTestRunner::class)
class SessionActionsTest {

    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        wimple.setApplicationContext(app)
        LocalReviewQueue.clear(app)
        MerchantMappingDBHandler(app).clear()
    }

    @After
    fun tearDown() {
        LocalReviewQueue.clear(app)
        MerchantMappingDBHandler(app).clear()
        AiClassificationLog.clear(app)
        wimple.resetForTest()
    }

    @Test
    fun logout_wipesTheSession_andEveryLocalStore_butKeepsTheTermsAgreement() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        prefs.edit()
            .putBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, true)
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, true)
            .putBoolean("pref_bankNotiEnable", true)
            .apply()
        LocalReviewQueue.add(app, "com.kbcard", "KB카드", "[KB카드] 출금", "GS25 12,000원")
        MerchantMappingDBHandler(app).upsert("GS25 강남점", "expense", "expenses", "x41", "assets", "x1")
        assertTrue(wimple.isAuthed)

        val restart = SessionActions.logout(app)

        assertFalse(wimple.isAuthed)
        assertEquals("", authPrefs(app).getString("token", null))
        assertEquals("", authPrefs(app).getString("section_id", null))
        assertTrue("the terms stay agreed", authPrefs(app).getBoolean("terms_agreed", false))

        assertFalse(prefs.getBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, false))
        assertFalse(prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, false))
        assertFalse(prefs.getBoolean("pref_bankNotiEnable", true))
        assertTrue("XML defaults are seeded again", prefs.contains("pref_bankNotiSortOrder"))

        assertEquals(0, LocalReviewQueue.count(app))
        assertTrue(MerchantMappingDBHandler(app).findAll().isEmpty())

        assertEquals(SplashScreenActivity::class.java.name, restart.component?.className)
        assertTrue(restart.hasExtra("auth_again"))
    }

    @Test
    fun logout_withoutAnyLearnedData_stillRestartsAtTheLogin() {
        val restart = SessionActions.logout(app)

        assertFalse(wimple.isAuthed)
        assertTrue(restart.hasExtra("auth_again"))
    }

    @Test
    fun switchSection_savesTheChoice_clearsTheCache_andRestartsWithoutLoggingOut() {
        wimple.setDefaultSectionID("s1")

        val restart = SessionActions.switchSection(app, "s2", "회사")

        assertTrue(wimple.isAuthed)
        assertEquals("s2", wimple.defaultSectionID)
        assertTrue(wimple.defaultSectionName.startsWith("회사"))
        assertEquals("s2", authPrefs(app).getString("section_id", null))
        assertEquals("회사", authPrefs(app).getString("section_name", null))
        assertEquals("tok", authPrefs(app).getString("token", null))
        assertEquals(SplashScreenActivity::class.java.name, restart.component?.className)
        assertFalse(restart.hasExtra("auth_again"))
    }
}
