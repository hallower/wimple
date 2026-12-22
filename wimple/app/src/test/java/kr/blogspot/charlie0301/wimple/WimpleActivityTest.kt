package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import android.view.Menu
import androidx.appcompat.view.menu.MenuBuilder
import androidx.fragment.app.Fragment
import com.google.android.material.navigation.NavigationView
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.fakes.RoboMenuItem
import java.time.Duration

/**
 * The main screen: which fragment opens, how the drawer and the handler messages route, the
 * toolbar badges, and the hand-off from other screens.
 */
@RunWith(RobolectricTestRunner::class)
class WimpleActivityTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        LocalReviewQueue.clear(app)
    }

    @After
    fun tearDown() {
        LocalReviewQueue.clear(app)
        fake.close()
        wimple.resetForTest()
    }

    private fun launch(intent: Intent? = null): ActivityController<WimpleActivity> {
        val controller = if (intent == null) Robolectric.buildActivity(WimpleActivity::class.java)
        else Robolectric.buildActivity(WimpleActivity::class.java, intent)
        return controller.setup()
    }

    private fun currentFragment(activity: WimpleActivity): Fragment? =
        activity.supportFragmentManager.findFragmentById(R.id.fragment_container)

    private fun headerText(activity: WimpleActivity, id: Int): String =
        activity.findViewById<NavigationView>(R.id.nav_view).getHeaderView(0).findViewById<TextView>(id).text.toString()

    private fun openMenu(id: Int) = Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, id)

    /** The toolbar menu as the activity builds it; Robolectric does not inflate it by itself. */
    private fun optionsMenu(activity: WimpleActivity): Menu =
        MenuBuilder(activity).also { activity.onCreateOptionsMenu(it) }

    // -------------------- floating button --------------------

    /** Its icon says where the next tap leads; after a change of the display mode the settings
     *  screen came back with the icon of the entry form. */
    @Test
    fun aRecreatedScreen_keepsTheIconOfTheFloatingButton() {
        seedSession(app)
        val controller = launch(openMenu(R.id.menu_preference))
        idleMain()
        fun icon(activity: WimpleActivity) = shadowOf(
            activity.findViewById<android.widget.ImageView>(R.id.fab).drawable
        ).createdFromResId
        val before = icon(controller.get())
        assertEquals(R.drawable.ic_page_insert, before)

        val again = controller.recreate().get()

        assertTrue(currentFragment(again) is SettingsHostFragment)
        assertEquals(before, icon(again))
    }

    // -------------------- start --------------------

    /** Each return to the app asked the server for the user, at an API call each time. */
    @Test
    fun comingBackToTheApp_showsTheUserWithoutAskingTheServerAgain() {
        seedSession(app)
        val controller = launch()
        val activity = controller.get()
        drainUntil { headerText(activity, R.id.my_profile_name) == "홍길동" }
        val asked = fake.count("GET", "api/user.json")

        controller.pause().stop()
        controller.restart().start().resume()
        AppFlowTestSupport.settle(400)

        assertEquals(asked, fake.count("GET", "api/user.json"))
        assertEquals("홍길동", headerText(activity, R.id.my_profile_name))
    }

    @Test
    fun authedStart_opensTheEntryForm_andShowsTheUser() {
        seedSession(app)

        val activity = launch().get()

        assertTrue(currentFragment(activity) is TransactionInsertFragment)
        assertNull("no login screen on top", shadowOf(activity).nextStartedActivity)
        drainUntil { headerText(activity, R.id.my_profile_name) == "홍길동" }
        assertTrue(fake.requested("api/user.json"))
        assertEquals("가계부 " + app.getString(R.string.section), headerText(activity, R.id.section_title))
        // The remaining API quota the server last reported, after the label.
        val quota = headerText(activity, R.id.my_profile_level)
        assertTrue(quota, quota.startsWith(app.getString(R.string.number_api_count) + " "))
        assertTrue(quota, quota.substringAfterLast(' ').toInt() in 1..199)
        assertTrue(wimple.isInitializedFinished)
    }

    @Test
    fun aSectionNameStoredWithTheSuffix_byAnOlderVersion_isShownOnce_andRepaired() {
        // Older versions stored "가계부 Section" when the user switched sections; the header
        // then read "가계부 Section Section".
        seedSession(app)
        val suffix = app.getString(R.string.section)
        AppFlowTestSupport.authPrefs(app).edit().putString("section_name", "가계부 $suffix").apply()

        val activity = launch().get()

        drainUntil { wimple.isInitializedFinished && headerText(activity, R.id.section_title) == "가계부 $suffix" }
        assertEquals("가계부", AppFlowTestSupport.authPrefs(app).getString("section_name", null))
    }

    @Test
    fun restartAfterProcessDeath_keepsTheChosenSection() {
        // The user works in the second of two sections; the system recreates the main
        // screen directly (no splash) after killing the process in the background.
        seedSession(app, sectionId = "s2")
        AppFlowTestSupport.authPrefs(app).edit().putString("section_name", "회사").apply()
        fake.sections = """{"code":200,"rest_of_api":"198","results":{
            "s1":{"section_id":"s1","title":"가계부","memo":"","currency":"KRW","total_assets":"0","total_liabilities":"0",
                  "skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd","isolation":"n"},
            "s2":{"section_id":"s2","title":"회사","memo":"","currency":"KRW","total_assets":"0","total_liabilities":"0",
                  "skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd","isolation":"n"}}}"""

        val activity = launch().get()
        drainUntil { wimple.isInitializedFinished }
        drainUntil { headerText(activity, R.id.my_profile_name) == "홍길동" }

        assertEquals("s2", wimple.defaultSectionID)
        assertEquals("s2", AppFlowTestSupport.authPrefs(app).getString("section_id", null))
        assertEquals("회사 " + app.getString(R.string.section), headerText(activity, R.id.section_title))
        assertFalse(fake.requested("api/sections/default.json"))
    }

    @Test
    fun withoutASession_theLoginScreenIsPutOnTop() {
        val activity = launch().get()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(SplashScreenActivity::class.java.name, started.component?.className)
        assertFalse(started.hasExtra("auth_again"))
        assertFalse(activity.isFinishing)
        assertTrue(fake.paths.isEmpty())
    }

    /**
     * Back on the login screen, or the terms declined there, brought this screen back, and
     * it opened the login screen again: the app could not be left.
     */
    @Test
    fun leavingTheLoginScreenWithoutSigningIn_closesTheApp() {
        val controller = launch()
        val activity = controller.get()
        assertEquals(SplashScreenActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)

        // The login screen is closed without a login: this screen comes back.
        controller.pause().resume()

        assertTrue(activity.isFinishing)
        assertEquals(null, shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun signingInAfterTheLoginScreen_keepsTheAppOpen_andAskingAgainLaterWorks() {
        val controller = launch()
        val activity = controller.get()
        shadowOf(activity).nextStartedActivity
        // The login screen signs in and brings this screen back.
        seedSession(app)
        wimple.resetForTest()
        wimple.setApplicationContext(app)
        controller.pause().resume()
        assertFalse(activity.isFinishing)
        assertEquals(null, shadowOf(activity).nextStartedActivity)

        // Signed out later in the same screen: the login screen is offered once more.
        AppFlowTestSupport.authPrefs(app).edit().clear().commit()
        wimple.resetForTest()
        wimple.setApplicationContext(app)
        controller.pause().resume()
        assertFalse(activity.isFinishing)
        assertEquals(SplashScreenActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
    }

    /** The ledger could not be fetched at the login: it is asked for again on the next return. */
    @Test
    fun aLedgerNotFetchedAtTheLogin_isAskedForAgainOnReturn() {
        seedSession(app, sectionId = null)
        fake.failing += "api/sections/default.json"
        val controller = launch()
        drainUntil { wimple.isInitializedFinished }
        assertEquals("", wimple.defaultSectionID)

        fake.failing.clear()
        controller.pause().stop().restart().start().resume()

        drainUntil { wimple.defaultSectionID == "s7" }
    }

    /** Signed in again as someone else over the open screen: the old user's screen is not kept. */
    @Test
    fun anotherUserSigningInOverTheOpenScreen_getsAFreshScreen() {
        seedSession(app)
        val controller = launch()
        val before = currentFragment(controller.get())
        controller.pause()
        wimple.resetForTest()
        seedSession(app, userId = "u2")
        controller.resume()
        idleMain()

        assertTrue(currentFragment(controller.get()) is TransactionInsertFragment)
        assertFalse(before === currentFragment(controller.get()))
    }

    @Test
    fun theSameUserSigningInAgain_keepsTheOpenScreen() {
        seedSession(app)
        val controller = launch()
        val before = currentFragment(controller.get())
        controller.pause()
        wimple.resetForTest()
        seedSession(app)
        controller.resume()
        idleMain()

        assertTrue(before === currentFragment(controller.get()))
    }

    /** Brought back by the system, without the launch screen: the ledger list is not in yet. */
    @Test
    fun whooingNotificationBadge_isFetched_onceTheSessionIsReady() {
        seedSession(app)
        fake.delays["api/sections.json"] = 700
        launch()
        assertFalse(wimple.isInitializedFinished)

        drainUntil { fake.requested("api/notifications.json") }
    }

    /** The launch dialogs wait for a login: the backup's owner cannot be checked before. */
    @Test
    fun withoutASession_theFirstRunCheckIsNotUsedUp() {
        AppFlowTestSupport.authPrefs(app).edit().remove("backup_first_run_checked").apply()

        launch()
        AppFlowTestSupport.settle(200)

        assertFalse(AppFlowTestSupport.authPrefs(app).getBoolean("backup_first_run_checked", false))
    }

    @Test
    fun openMenuExtra_routesToThatScreen_andIsUsedOnce() {
        seedSession(app)

        val activity = launch(openMenu(R.id.menu_transaction_list)).get()

        assertTrue(currentFragment(activity) is TransactionListFragment)
        assertFalse(activity.intent.hasExtra(WimpleActivity.EXTRA_OPEN_MENU))
    }

    // -------------------- navigation --------------------

    @Test
    fun drawerSelection_switchesTheScreen_andKeepsItWhenReselected() {
        seedSession(app)
        val activity = launch().get()

        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(R.id.menu_saving)))
        idleMain()
        val saving = currentFragment(activity)
        assertTrue(saving is SavingStateSummaryFragment)

        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(R.id.menu_saving)))
        idleMain()
        assertSame(saving, currentFragment(activity))

        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(R.id.menu_preference)))
        idleMain()
        assertTrue(currentFragment(activity) is SettingsHostFragment)
    }

    @Test
    fun editRequestFromTheList_switchesToTheForm_inEditMode() {
        seedSession(app)
        val activity = launch(openMenu(R.id.menu_transaction_list)).get()
        val item = Item("e1", "expenses", "x41", "assets", "x1", "점심", 10000.0)

        WimpleActivity.sm(CommandID.MODIFY_ENTRY, item)
        idleMain()
        assertTrue(currentFragment(activity) is TransactionInsertFragment)

        // The edit itself is replayed once the form is on screen.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("점심", activity.findViewById<EditText>(R.id.insert_entry_title).text.toString())
        assertEquals(app.getString(R.string.mode_entry_modify), activity.findViewById<TextView>(R.id.btn_submit).text.toString())
    }

    @Test
    fun newIntent_withAPrefill_fillsTheOpenForm() {
        seedSession(app)
        val controller = launch()
        val activity = controller.get()
        assertTrue(currentFragment(activity) is TransactionInsertFragment)

        controller.newIntent(
            openMenu(R.id.menu_transaction_insert).putExtra(WimpleActivity.EXTRA_PREFILL_TITLE, "커피")
        )
        idleMain()

        assertEquals("커피", activity.findViewById<EditText>(R.id.insert_entry_title).text.toString())
        assertFalse(activity.intent.hasExtra(WimpleActivity.EXTRA_PREFILL_TITLE))
    }

    @Test
    fun newIntent_forAnotherScreen_opensIt_withItsArguments() {
        seedSession(app)
        val controller = launch()

        controller.newIntent(
            openMenu(R.id.menu_transaction_insert).putExtra(WimpleActivity.EXTRA_PREFILL_TITLE, "택시")
        )
        idleMain()
        controller.newIntent(openMenu(R.id.menu_transaction_list))
        idleMain()

        assertTrue(currentFragment(controller.get()) is TransactionListFragment)
    }

    // -------------------- messages --------------------

    @Test
    fun toastMessages_areShownAsASnackbar() {
        seedSession(app)
        val activity = launch().get()

        WimpleActivity.sm(CommandID.TOAST_SHORT, "저장했습니다")
        idleMain()

        val text = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        // Seen missing once in a full run and never again; say what the screen looked like.
        assertNotNull(
            "no snackbar: fragment=${currentFragment(activity)} finishing=${activity.isFinishing} " +
                "next=${shadowOf(activity).peekNextStartedActivity()?.component?.className}",
            text
        )
        assertEquals("저장했습니다", text.text.toString())
    }

    /**
     * The launch suggestion on a phone that can run the model but has not fetched it yet.
     * Accepting it promises a one-time download; nothing used to start one.
     */
    @Test
    fun acceptingTheSuggestion_onAPhoneWithTheModelNotFetchedYet_startsTheDownload() {
        seedSession(app)
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        GenAiAvailability.backend = object : GenAiAvailability.Backend {
            override suspend fun checkStatus() = GenAiAvailability.Status.DOWNLOADABLE
            override fun download(): kotlinx.coroutines.flow.Flow<GenAiAvailability.DownloadEvent> {
                downloads.incrementAndGet()
                return kotlinx.coroutines.flow.flowOf(GenAiAvailability.DownloadEvent.STARTED)
            }
        }
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(app)
        prefs.edit()
            .putString(GenAiAvailability.KEY_CACHED_STATUS, GenAiAvailability.Status.DOWNLOADABLE.name)
            .putInt(LocalReviewSuggestion.KEY_LAST_VERSION, 0)
            .commit()
        android.provider.Settings.Secure.putString(
            app.contentResolver, "enabled_notification_listeners",
            "${app.packageName}/${BankNotificationListener::class.java.name}"
        )
        try {
            launch()
            drainUntil { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            assertEquals("nothing is fetched before the user says yes", 0, downloads.get())

            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            idleMain()

            assertTrue(prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, false))
            drainUntil { downloads.get() == 1 }
        } finally {
            GenAiAvailability.resetForTest()
            android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        }
    }

    /**
     * A message that arrives while another is showing waits its turn. The snackbar library holds
     * the waiting one only weakly, so a memory clean-up in that gap used to lose it for good.
     */
    @Test
    fun aMessageWaitingBehindAnother_survivesAMemoryCleanUp() {
        seedSession(app)
        val activity = launch().get()
        WimpleActivity.sm(CommandID.TOAST_SHORT, "첫 번째")
        idleMain()

        WimpleActivity.sm(CommandID.TOAST_SHORT, "두 번째")
        val main = shadowOf(Looper.getMainLooper())
        repeat(200) {
            System.gc()
            if (main.isIdle) main.idleFor(java.time.Duration.ofMillis(20)) else main.runOneTask()
        }

        val shown = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        assertNotNull("the second message was lost", shown)
        assertEquals("두 번째", shown.text.toString())
    }

    @Test
    fun messagesSentAfterTheScreenIsGone_areDropped() {
        seedSession(app)
        val controller = launch()
        controller.pause().stop().destroy()

        // A fragment callback may still fire after the activity is gone; it must not crash.
        WimpleActivity.sm(CommandID.TOAST_SHORT, "늦은 메시지")
        WimpleActivity.smd(CommandID.TOAST_SHORT, "늦은 메시지", 10)
        idleMain()
    }

    // -------------------- toolbar badges --------------------

    @Test
    fun reviewQueueBadge_showsOnlyWhileRowsAreWaiting() {
        seedSession(app)
        LocalReviewQueue.add(app, "com.kbcard", "KB카드", "[KB카드] 출금", "GS25 12,000원")

        val activity = launch().get()
        val menu = optionsMenu(activity)
        assertTrue(menu.findItem(R.id.action_review_queue).isVisible)

        LocalReviewQueue.clear(app)
        activity.refreshReviewQueueBadge()
        assertFalse(menu.findItem(R.id.action_review_queue).isVisible)
    }

    @Test
    fun reviewQueueAction_opensTheReviewScreen() {
        seedSession(app)
        val activity = launch().get()

        activity.onOptionsItemSelected(RoboMenuItem(R.id.action_review_queue))

        assertEquals(
            BankNotificationReviewActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className
        )
    }

    @Test
    fun whooingNotificationBadge_showsWhenTheServerReportsUnread() {
        seedSession(app)
        fake.notifications = """{"code":200,"rest_of_api":"150","results":{"notification":{"badgeCount":3}}}"""
        // The splash screen has already loaded the sections before the main screen opens.
        wimple.setApplicationContext(app)
        wimple.getAllSections(true)
        drainUntil { wimple.isInitializedFinished }

        val activity = launch().get()
        val menu = optionsMenu(activity)
        drainUntil { menu.findItem(R.id.action_whooing_notifications).isVisible }

        assertTrue(fake.requested("api/notifications.json"))
    }

    @Test
    fun whooingNotificationBadge_isHiddenWhenThereIsNothingUnread() {
        seedSession(app)
        wimple.setApplicationContext(app)
        wimple.getAllSections(true)
        drainUntil { wimple.isInitializedFinished }

        val activity = launch().get()
        val menu = optionsMenu(activity)
        drainUntil { fake.requested("api/notifications.json") }
        idleMain()

        assertFalse(menu.findItem(R.id.action_whooing_notifications).isVisible)
    }

    // -------------------- state --------------------

    @Test
    fun recreation_restoresTheOpenScreen() {
        seedSession(app)
        val controller = launch(openMenu(R.id.menu_debt))
        assertTrue(currentFragment(controller.get()) is DebtStateSummaryFragment)

        val recreated = controller.recreate()
        idleMain()

        assertTrue(currentFragment(recreated.get()) is DebtStateSummaryFragment)
    }
}
