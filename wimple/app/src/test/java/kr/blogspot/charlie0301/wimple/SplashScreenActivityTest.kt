package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.authPrefs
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * The launch screen as the user meets it: terms, stored session, login page, token
 * exchange, and the hand-over to the main screen.
 */
@RunWith(RobolectricTestRunner::class)
class SplashScreenActivityTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
    }

    @After
    fun tearDown() {
        fake.close()
        wimple.resetForTest()
    }

    private fun launch(intent: Intent? = null): ActivityController<SplashScreenActivity> {
        val controller = if (intent == null) Robolectric.buildActivity(SplashScreenActivity::class.java)
        else Robolectric.buildActivity(SplashScreenActivity::class.java, intent)
        return controller.setup()
    }

    private fun webView(activity: SplashScreenActivity): WebView = activity.findViewById(R.id.webview)

    private fun loginPageUrl(activity: SplashScreenActivity) = shadowOf(webView(activity)).lastLoadedUrl

    private fun mainScreenOpened(activity: SplashScreenActivity): Boolean =
        shadowOf(activity).nextStartedActivity?.component?.className == WimpleActivity::class.java.name

    private fun request(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    // -------------------- terms --------------------

    @Test
    fun firstRun_asksForTheTerms_andAgreeingStartsTheLogin() {
        val activity = launch().get()

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog?
        assertNotNull("terms dialog", dialog)
        assertTrue(dialog!!.isShowing)
        assertTrue("nothing is requested before the user agrees", fake.paths.isEmpty())

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleMain()

        assertTrue(authPrefs(app).getBoolean("terms_agreed", false))
        drainUntil { loginPageUrl(activity)?.contains("token=tmp1") == true }
        assertTrue(fake.requested("app_auth/request_token"))
    }

    @Test
    fun decliningTheTerms_closesTheApp() {
        val activity = launch().get()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idleMain()

        assertTrue(activity.isFinishing)
        assertFalse(authPrefs(app).getBoolean("terms_agreed", false))
        assertTrue(fake.paths.isEmpty())
    }

    // -------------------- stored session --------------------

    @Test
    fun storedSession_loadsTheSections_andOpensTheMainScreen() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }

        assertTrue(activity.isFinishing)
        assertTrue(fake.requested("api/sections.json"))
        assertFalse(fake.requested("api/sections/default.json"))
        assertTrue(wimple.isInitializedFinished)
        // The caches the main screen needs are warmed before it opens.
        assertTrue(fake.requested("api/accounts.json_array"))
        assertNull("login page is not shown", loginPageUrl(activity))
    }

    @Test
    fun storedSession_withoutASection_takesTheDefaultSection() {
        agreeTerms(app)
        seedSession(app, sectionId = null)

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }

        assertTrue(fake.requested("api/sections/default.json"))
        assertEquals("s7", authPrefs(app).getString("section_id", null))
        assertEquals("우리집", authPrefs(app).getString("section_name", null))
    }

    @Test
    fun storedSession_whenTheServerFails_stillOpensTheMainScreenWithTheCache() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        fake.failing += "api/sections.json"

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }

        assertTrue(wimple.isAuthed)
        assertNull(loginPageUrl(activity))
    }

    @Test
    fun authAgain_dropsTheStoredSession_andShowsTheLoginPage() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")

        val activity = launch(SplashScreenActivity.authAgainIntent(app)).get()

        assertFalse(wimple.isAuthed)
        assertEquals("", authPrefs(app).getString("token", null))
        drainUntil { loginPageUrl(activity)?.contains("token=tmp1") == true }
        assertFalse(mainScreenOpened(activity))
        assertEquals(app.getString(R.string.notice_need_auth), ShadowToast.getTextOfLatestToast())
    }

    /**
     * Reopened from Recents, the task starts again with the intent that asked for the new
     * login. The user has signed in since: that login stays.
     */
    @Test
    fun authAgain_broughtBackByRecents_keepsTheNewLogin() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")

        launch(
            SplashScreenActivity.authAgainIntent(app)
                .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        ).get()

        assertTrue(wimple.isAuthed)
        assertEquals("tok", authPrefs(app).getString("token", null))
    }

    /**
     * The launch screen is open to every app. Another app starting it with "auth_again"
     * used to sign the user out.
     */
    @Test
    fun authAgain_sentByAnotherApp_keepsTheLogin() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")

        val activity = launch(Intent(app, SplashScreenActivity::class.java).putExtra("auth_again", "")).get()

        assertTrue(wimple.isAuthed)
        assertEquals("tok", authPrefs(app).getString("token", null))
        drainUntil { mainScreenOpened(activity) }
    }

    /** Every screen [activity] asked for since the start, oldest first. */
    private fun startedScreens(activity: SplashScreenActivity) =
        generateSequence { shadowOf(activity).nextStartedActivity }.map { it.component?.className }.toList()

    /**
     * The token was revoked on Whooing: the 405 restarts the app at the login page. The same
     * answer also counted as "login done", and the main screen was opened beside it.
     */
    @Test
    fun aRevokedToken_atTheStart_goesToTheLoginPage_andNotToTheMainScreen() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        fake.custom["api/sections.json"] = """{"code":405,"message":"token"}"""

        val activity = launch().get()
        drainUntil { !wimple.isAuthed }
        AppFlowTestSupport.settle(500)

        assertEquals(listOf<String?>(SplashScreenActivity::class.java.name), startedScreens(activity))
        assertFalse(wimple.isInitializedFinished)
    }

    /** A server that does not answer held the splash screen for up to 15 s per address. */
    @Test
    fun aServerThatDoesNotAnswer_doesNotHoldTheApp_whenALedgerIsKnown() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        fake.delays["api/sections.json"] = 2500

        val activity = launch().get()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))

        assertTrue(mainScreenOpened(activity))
    }

    /** Home pressed during the login: the app must not jump to the front, nor close unseen. */
    @Test
    fun leftInTheBackground_theMainScreenWaitsForTheReturn() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        fake.delays["api/sections.json"] = 700
        val controller = launch()
        controller.pause().stop()
        assertFalse(wimple.isInitializedFinished)
        drainUntil { wimple.isInitializedFinished }
        AppFlowTestSupport.settle(300)
        assertFalse(controller.get().isFinishing)
        assertFalse(mainScreenOpened(controller.get()))

        controller.restart().start().resume()
        drainUntil { mainScreenOpened(controller.get()) }
    }

    /** "isolation":"n" means an ordinary ledger; it was read as "no default ledger". */
    @Test
    fun aDefaultLedgerMarkedNotIsolated_isTaken() {
        agreeTerms(app)
        seedSession(app, sectionId = null)
        fake.defaultSection = fake.defaultSection.replace("\"title\":\"우리집\"", "\"title\":\"우리집\",\"isolation\":\"n\"")

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }

        assertEquals("s7", authPrefs(app).getString("section_id", null))
    }

    // -------------------- login page --------------------

    @Test
    fun noSession_showsTheLoginPage_withTheTempToken() {
        agreeTerms(app)

        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }

        assertEquals("https://whooing.com/app_auth/authorize?token=tmp1", loginPageUrl(activity))
        assertEquals(View.VISIBLE, webView(activity).visibility)
        assertFalse(mainScreenOpened(activity))
    }

    @Test
    fun loginPage_pinReturn_exchangesTheToken_andOpensTheMainScreen() {
        agreeTerms(app)
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        val handled = client.shouldOverrideUrlLoading(
            webView(activity), request("https://whooing.com/app_auth/authorize?pin=5678&x=1")
        )
        drainUntil { mainScreenOpened(activity) }

        assertTrue(handled)
        assertEquals(View.INVISIBLE, webView(activity).visibility)
        val exchange = fake.paths.indexOfFirst { it.startsWith("/app_auth/access_token") }
        assertTrue(exchange >= 0)
        assertTrue(fake.bodies[exchange].contains("pin=5678"))
        assertTrue(fake.bodies[exchange].contains("token=tmp1"))
        assertEquals("newtok", authPrefs(app).getString("token", null))
        assertEquals("u9", wimple.userID)
        assertTrue(wimple.isInitializedFinished)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun loginPage_logoutLink_closesTheApp() {
        agreeTerms(app)
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        client.shouldOverrideUrlLoading(webView(activity), request("https://whooing.com/logout"))
        idleMain()

        assertTrue(activity.isFinishing)
        assertEquals(app.getString(R.string.program_exit), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun loginPage_outsideLink_opensTheBrowser() {
        agreeTerms(app)
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        val handled = client.shouldOverrideUrlLoading(webView(activity), request("https://example.com/help"))

        assertTrue(handled)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("https://example.com/help", started.dataString)
        assertFalse(activity.isFinishing)
    }

    /** The ledger in use was deleted on Whooing: every request for it failed from then on. */
    @Test
    fun aLedgerDeletedOnWhooing_isLeftForOneThatStillExists() {
        agreeTerms(app)
        seedSession(app, sectionId = "s9")

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }
        idleMain()

        assertEquals("s1", wimple.defaultSectionID)
        assertEquals("s1", authPrefs(app).getString("section_id", null))
        assertEquals(app.getString(R.string.section_gone_switched, "가계부"), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aLedgerStillOnWhooing_staysChosen() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")

        val activity = launch().get()
        drainUntil { mainScreenOpened(activity) }

        assertEquals("s1", authPrefs(app).getString("section_id", null))
    }

    /** Back pressed while the stored login was being checked: the main screen opened anyway. */
    @Test
    fun leavingWhileTheLoginRuns_doesNotOpenTheMainScreen() {
        agreeTerms(app)
        seedSession(app, sectionId = "s1")
        fake.delays["api/sections"] = 500
        val controller = launch()
        val activity = controller.get()

        activity.finish()
        drainUntil { wimple.isInitializedFinished == true }
        AppFlowTestSupport.settle(300)

        assertFalse(mainScreenOpened(activity))
    }

    /** A page whose name only starts like Whooing's: its "pin=" was taken for the login's. */
    @Test
    fun loginPage_aLookalikeSite_isNotTakenForWhooing() {
        agreeTerms(app)
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        client.shouldOverrideUrlLoading(webView(activity), request("https://whooing.com.example.net/x?pin=1111"))
        AppFlowTestSupport.settle(300)

        assertFalse(fake.requested("app_auth/access_token"))
        assertEquals("https://whooing.com.example.net/x?pin=1111", shadowOf(activity).nextStartedActivity.dataString)
    }

    /** mailto: and tel: links have no host: the screen crashed on them. */
    @Test
    fun loginPage_aLinkWithoutAHost_doesNotCrash() {
        agreeTerms(app)
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        assertTrue(client.shouldOverrideUrlLoading(webView(activity), request("mailto:help@example.com")))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun whooingHosts_areTheSiteAndItsSubdomainsOnly() {
        assertTrue(SplashScreenActivity.isWhooingHost("whooing.com"))
        assertTrue(SplashScreenActivity.isWhooingHost("new.whooing.com"))
        assertFalse(SplashScreenActivity.isWhooingHost("whooing.com.example.net"))
        assertFalse(SplashScreenActivity.isWhooingHost("notwhooing.com"))
        assertFalse(SplashScreenActivity.isWhooingHost(null))
    }

    @Test
    fun tempTokenFailure_closesTheApp() {
        agreeTerms(app)
        fake.failing += "app_auth/request_token"

        val activity = launch().get()
        drainUntil { activity.isFinishing }

        assertEquals(app.getString(R.string.fatal_error), ShadowToast.getTextOfLatestToast())
        assertNull(loginPageUrl(activity))
    }

    @Test
    fun failedTokenExchange_closesTheApp_andKeepsNoSession() {
        agreeTerms(app)
        fake.failing += "app_auth/access_token"
        val activity = launch().get()
        drainUntil { loginPageUrl(activity) != null }
        val client = shadowOf(webView(activity)).webViewClient!!

        client.shouldOverrideUrlLoading(webView(activity), request("https://whooing.com/app_auth/authorize?pin=0000"))
        drainUntil { activity.isFinishing }

        assertFalse(wimple.isAuthed)
        assertFalse(mainScreenOpened(activity))
    }
}
