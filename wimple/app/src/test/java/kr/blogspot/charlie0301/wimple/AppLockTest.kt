package kr.blogspot.charlie0301.wimple

import android.app.Application
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import androidx.preference.CheckBoxPreference
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowToast

/**
 * The app lock as the owner meets it: at launch, and on its switch in the settings. The
 * system prompt itself does not exist here, so the tests answer in its place.
 */
@RunWith(RobolectricTestRunner::class)
class AppLockTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()

    /** The prompt the app is waiting on, or null when none was shown. */
    private var prompt: AppLock.Listener? = null
    private var promptsShown = 0

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        deviceAnswers(BiometricManager.BIOMETRIC_SUCCESS)
        AppLock.prompter = { _, _, _, listener ->
            promptsShown++
            prompt = listener
        }
    }

    @After
    fun tearDown() {
        AppLock.resetForTest()
        fake.close()
        wimple.resetForTest()
    }

    private fun deviceAnswers(code: Int) {
        AppLock.deviceCheck = { code }
    }

    private fun turnLockOn() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, true).commit()
    }

    private fun lockIsOn() =
        PreferenceManager.getDefaultSharedPreferences(app).getBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, false)

    private fun launchSplash(): SplashScreenActivity =
        Robolectric.buildActivity(SplashScreenActivity::class.java).setup().get()

    private fun mainScreenOpened(activity: SplashScreenActivity): Boolean =
        shadowOf(activity).peekNextStartedActivity()?.component?.className == WimpleActivity::class.java.name

    /** Lets the login finish, so only the lock can still be holding the splash screen. */
    private fun waitForLogin() = drainUntil { wimple.isInitializedFinished }

    // -------------------- at launch --------------------

    @Test
    fun lockOff_opensTheMainScreen_withoutAsking() {
        val activity = launchSplash()
        drainUntil { mainScreenOpened(activity) }

        assertEquals(0, promptsShown)
    }

    @Test
    fun lockOn_waitsForTheOwner_andOpensTheMainScreenOnceTheyPass() {
        turnLockOn()
        val activity = launchSplash()
        waitForLogin()
        idleMain()

        assertEquals(1, promptsShown)
        assertFalse("the ledger stays closed until the owner passes", mainScreenOpened(activity))
        assertFalse(activity.isFinishing)

        prompt!!.onSucceeded()
        drainUntil { mainScreenOpened(activity) }
        assertTrue(activity.isFinishing)
    }

    @Test
    fun lockOn_passingBeforeTheLoginFinishes_stillOpensTheMainScreen() {
        turnLockOn()
        fake.delayMs = 300
        val activity = launchSplash()
        prompt!!.onSucceeded()
        idleMain()
        assertFalse("login is still running", mainScreenOpened(activity))

        drainUntil { mainScreenOpened(activity) }
    }

    @Test
    fun lockOn_aCancelledPrompt_closesTheApp_andSaysWhy() {
        turnLockOn()
        val activity = launchSplash()
        waitForLogin()

        prompt!!.onError(BiometricPrompt.ERROR_USER_CANCELED, "Authentication canceled")
        idleMain()

        assertTrue(activity.isFinishing)
        assertFalse(mainScreenOpened(activity))
        assertTrue(ShadowToast.getTextOfLatestToast().contains("Authentication canceled"))
    }

    @Test
    fun lockOn_tooManyFailedAttempts_closesTheApp() {
        turnLockOn()
        val activity = launchSplash()
        waitForLogin()

        prompt!!.onError(BiometricPrompt.ERROR_LOCKOUT, "Too many attempts")
        idleMain()

        assertTrue(activity.isFinishing)
        assertFalse(mainScreenOpened(activity))
    }

    /** The lockout this guards against: every fingerprint and the screen lock were removed. */
    @Test
    fun lockOn_aPhoneWithNoLockLeft_letsTheOwnerIn_andSaysSo() {
        turnLockOn()
        deviceAnswers(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)

        val activity = launchSplash()
        drainUntil { mainScreenOpened(activity) }

        assertEquals("nothing can be asked on such a phone", 0, promptsShown)
        assertEquals(app.getString(R.string.app_lock_skipped_no_device_lock), ShadowToast.getTextOfLatestToast())
        assertTrue("the lock stays on for when a screen lock is set up again", lockIsOn())
    }

    @Test
    fun lockOn_aPhoneWithoutTheHardware_letsTheOwnerIn() {
        turnLockOn()
        deviceAnswers(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE)

        val activity = launchSplash()
        drainUntil { mainScreenOpened(activity) }
        assertEquals(0, promptsShown)
    }

    /** The check said "try", but the prompt itself then found nothing to ask for. */
    @Test
    fun lockOn_aPromptThatFindsNoLock_letsTheOwnerIn() {
        for (code in listOf(
            BiometricPrompt.ERROR_NO_BIOMETRICS,
            BiometricPrompt.ERROR_HW_NOT_PRESENT,
            BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL
        )) {
            turnLockOn()
            deviceAnswers(BiometricManager.BIOMETRIC_STATUS_UNKNOWN)
            val activity = launchSplash()
            waitForLogin()

            prompt!!.onError(code, "none")
            drainUntil { mainScreenOpened(activity) }
            assertEquals(app.getString(R.string.app_lock_skipped_no_device_lock), ShadowToast.getTextOfLatestToast())

            wimple.resetForTest()
            seedSession(app, sectionId = "s1")
            prompt = null
        }
    }

    /** A sensor that is busy is not a missing lock: the prompt is still shown. */
    @Test
    fun lockOn_aBusySensor_stillAsks() {
        turnLockOn()
        deviceAnswers(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE)

        val activity = launchSplash()
        waitForLogin()
        idleMain()

        assertEquals(1, promptsShown)
        assertFalse(mainScreenOpened(activity))
    }

    @Test
    fun lockOn_aPromptThatCannotBeShown_closesTheApp_insteadOfCrashing() {
        turnLockOn()
        AppLock.prompter = { _, _, _, _ -> throw IllegalStateException("no prompt on this phone") }

        val activity = launchSplash()
        idleMain()

        assertTrue(activity.isFinishing)
        assertFalse(mainScreenOpened(activity))
    }

    @Test
    fun aPromptAnsweringTwice_isCountedOnce() {
        val outcomes = mutableListOf<AppLock.Outcome>()
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()

        AppLock.authenticate(host, "sub") { outcomes.add(it) }
        prompt!!.onError(BiometricPrompt.ERROR_CANCELED, "cancelled")
        prompt!!.onSucceeded()

        assertEquals(1, outcomes.size)
        assertTrue(outcomes[0] is AppLock.Outcome.Failed)
    }

    // -------------------- screens opened without the launch screen --------------------

    private fun startedScreen(activity: android.app.Activity): String? =
        shadowOf(activity).peekNextStartedActivity()?.component?.className

    /**
     * Android killed the app in the background; Recents brings back the main screen as it
     * was, without the launch screen. It used to open the ledger without asking.
     */
    @Test
    fun lockOn_theMainScreenBroughtBackInANewProcess_goesThroughTheLock() {
        turnLockOn()

        val restored = Robolectric.buildActivity(WimpleActivity::class.java).create(android.os.Bundle()).get()

        assertTrue(restored.isFinishing)
        assertEquals(SplashScreenActivity::class.java.name, startedScreen(restored))
        assertNull("the saved screens are not brought back", restored.supportFragmentManager.findFragmentById(R.id.fragment_container))
    }

    @Test
    fun lockOn_theReviewScreenOpenedDirectly_goesThroughTheLock() {
        turnLockOn()

        val review = Robolectric.buildActivity(BankNotificationReviewActivity::class.java).create().get()

        assertTrue(review.isFinishing)
        assertEquals(SplashScreenActivity::class.java.name, startedScreen(review))
    }

    /** A page shared from another app while the app is locked: posted after the lock, not lost. */
    @Test
    fun lockOn_aSharedPage_isOpenedOnceTheOwnerPasses() {
        turnLockOn()
        val share = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
            .putExtra(android.content.Intent.EXTRA_TEXT, "https://example.com/news")
        val post = Robolectric.buildActivity(PostNewsActivity::class.java, share).create().get()
        assertTrue(post.isFinishing)

        val splash = launchSplash()
        waitForLogin()
        assertFalse(mainScreenOpened(splash))
        prompt!!.onSucceeded()
        drainUntil { splash.isFinishing }

        // Newest first; the share itself had started the launch screen before these two.
        val opened = generateSequence { shadowOf(splash).nextStartedActivity }.take(2).toList().reversed()
        assertEquals(listOf(WimpleActivity::class.java.name, PostNewsActivity::class.java.name),
            opened.map { it.component?.className })
        assertEquals("https://example.com/news", opened.last().getStringExtra(android.content.Intent.EXTRA_TEXT))
        assertNull("only once", AppLock.takeAfterUnlock())
    }

    @Test
    fun lockOn_oncePassed_theScreensOpenWithoutAskingAgain() {
        turnLockOn()
        val splash = launchSplash()
        waitForLogin()
        prompt!!.onSucceeded()
        drainUntil { mainScreenOpened(splash) }

        val main = Robolectric.buildActivity(WimpleActivity::class.java).create().get()

        assertFalse(main.isFinishing)
        assertEquals(1, promptsShown)
    }

    @Test
    fun lockOn_aFailedPrompt_leavesTheScreensLocked() {
        turnLockOn()
        launchSplash()
        prompt!!.onError(BiometricPrompt.ERROR_USER_CANCELED, "cancelled")
        idleMain()

        val main = Robolectric.buildActivity(WimpleActivity::class.java).create().get()

        assertTrue(main.isFinishing)
    }

    @Test
    fun lockOff_theMainScreenBroughtBack_opensAsBefore() {
        val main = Robolectric.buildActivity(WimpleActivity::class.java).create().get()

        assertFalse(main.isFinishing)
        assertFalse(AppLock.mustAsk(app))
    }

    // -------------------- the switch in the settings --------------------

    private fun openSettings(): CheckBoxPreference {
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        val fragment = GeneralSettingsFragment()
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        idleMain()
        return fragment.findPreference(SettingsFragment.KEY_BIOMETRIC_OPTION)!!
    }

    /** What a tap on the switch does: ask the listener, and flip only if it agrees. */
    private fun tap(pref: CheckBoxPreference) {
        val wanted = !pref.isChecked
        if (pref.callChangeListener(wanted)) pref.isChecked = wanted
        idleMain()
    }

    @Test
    fun turningTheLockOn_takesEffectOnlyAfterTheOwnerPasses() {
        val pref = openSettings()

        tap(pref)
        assertFalse("not yet", lockIsOn())
        assertEquals(1, promptsShown)

        prompt!!.onSucceeded()
        idleMain()
        assertTrue(pref.isChecked)
        assertTrue(lockIsOn())
    }

    @Test
    fun turningTheLockOn_cancelled_leavesItOff_andSaysWhy() {
        val pref = openSettings()

        tap(pref)
        prompt!!.onError(BiometricPrompt.ERROR_USER_CANCELED, "Authentication canceled")
        idleMain()

        assertFalse(pref.isChecked)
        assertFalse(lockIsOn())
        assertEquals("Authentication canceled", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun turningTheLockOn_onAPhoneWithNoLock_isRefused_withAHint() {
        deviceAnswers(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)
        val pref = openSettings()

        tap(pref)

        assertEquals(0, promptsShown)
        assertFalse(pref.isChecked)
        assertFalse(lockIsOn())
        assertEquals(app.getString(R.string.app_lock_needs_device_lock), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun turningTheLockOff_asksTheOwnerFirst() {
        turnLockOn()
        val pref = openSettings()
        assertTrue(pref.isChecked)

        tap(pref)
        assertTrue("still on until the owner passes", lockIsOn())

        prompt!!.onSucceeded()
        idleMain()
        assertFalse(lockIsOn())
    }

    @Test
    fun turningTheLockOff_cancelled_keepsItOn() {
        turnLockOn()
        val pref = openSettings()

        tap(pref)
        prompt!!.onError(BiometricPrompt.ERROR_NEGATIVE_BUTTON, "Cancel")
        idleMain()

        assertTrue(pref.isChecked)
        assertTrue(lockIsOn())
    }

    /** Before the fix the switch could not be turned off either once the fingerprints were gone. */
    @Test
    fun turningTheLockOff_onAPhoneWithNoLockLeft_worksWithoutAsking() {
        turnLockOn()
        deviceAnswers(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)
        val pref = openSettings()

        tap(pref)

        assertEquals(0, promptsShown)
        assertFalse(pref.isChecked)
        assertFalse(lockIsOn())
        assertNull("no warning is needed for turning it off", ShadowToast.getLatestToast())
    }

    @Test
    fun theRealDeviceCheck_answersWithoutThrowing() {
        AppLock.resetForTest()
        // Whatever this environment reports, asking must be safe.
        assertNotNull(AppLock.deviceHasNoLock(app))
    }
}
