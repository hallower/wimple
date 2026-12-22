package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
import org.robolectric.annotation.Config
import java.time.Duration

/** Getting around the main screen: Back, the floating button, and the title of each page. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "ko")
class NavigationTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(app)

    private val reports = listOf(
        R.id.menu_transaction_list, R.id.menu_financial_overview, R.id.menu_saving, R.id.menu_debt,
        R.id.menu_income_expense_overview, R.id.menu_income, R.id.menu_expense, R.id.menu_preference
    )

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        LocalReviewQueue.clear(app)
        seedSession(app)
    }

    @After
    fun tearDown() {
        fake.close()
        wimple.resetForTest()
    }

    private fun open(menuId: Int = R.id.menu_transaction_insert): ActivityController<WimpleActivity> =
        Robolectric.buildActivity(
            WimpleActivity::class.java,
            Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, menuId)
        ).setup().also { idleMain() }

    private fun page(activity: WimpleActivity): Fragment? =
        activity.supportFragmentManager.findFragmentById(R.id.fragment_container)

    private fun back(activity: WimpleActivity) {
        activity.onBackPressedDispatcher.onBackPressed()
        idleMain()
    }

    private fun button(activity: WimpleActivity) = activity.findViewById<View>(R.id.fab)

    private fun press(activity: WimpleActivity) {
        button(activity).performClick()
        idleMain()
    }

    private fun title(activity: WimpleActivity) = activity.findViewById<Toolbar>(R.id.toolbar).title.toString()
    private fun period(activity: WimpleActivity) = activity.findViewById<Toolbar>(R.id.toolbar).subtitle?.toString()

    // -------------------- Back --------------------

    @Test
    fun back_onAnyOtherPage_goesToTheEntryForm_andLeavesTheAppFromThere() {
        for (menu in reports) {
            val activity = open(menu).get()

            back(activity)
            assertFalse(activity.isFinishing)
            assertTrue("$menu", page(activity) is TransactionInsertFragment)

            back(activity)
            assertTrue("$menu", activity.isFinishing)
        }
    }

    @Test
    fun back_fromAnEntryOpenedInTheList_goesBackToTheList() {
        val controller = open(R.id.menu_transaction_list)
        WimpleActivity.sm(CommandID.MODIFY_ENTRY, Item("e1", "expenses", "x41", "assets", "x1", "점심", 10000.0))
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(page(controller.get()) is TransactionInsertFragment)
        assertEquals("거래 수정", title(controller.get()))

        val again = controller.recreate().get()
        assertEquals("거래 수정", title(again))
        back(again)
        assertTrue(page(again) is TransactionListFragment)
        assertEquals("거래 목록", title(again))

        back(again)
        assertTrue(page(again) is TransactionInsertFragment)
        back(again)
        assertTrue(again.isFinishing)
    }

    /** Opened from the review screen to be typed in by hand, Back left the app. */
    @Test
    fun back_fromANotificationOpenedInTheReview_goesBackToTheReview_andKeepsItQueued() {
        LocalReviewQueue.add(app, "com.kbcard", "KB카드", "[KB카드] 출금", "스타벅스 4,500원")
        val id = LocalReviewQueue.getAll(app).single().id
        val prefill = Intent(app, WimpleActivity::class.java)
            .putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_transaction_insert)
            .putExtra(WimpleActivity.EXTRA_PREFILL_TITLE, "스타벅스")
            .putExtra(WimpleActivity.EXTRA_REVIEW_ITEM_ID, id)
        for (menu in listOf(R.id.menu_transaction_insert, R.id.menu_expense)) {
            val controller = open(menu)
            if (menu == R.id.menu_transaction_insert) {
                controller.get().findViewById<TextView>(R.id.insert_entry_title).text = "저녁"
            }
            controller.newIntent(Intent(prefill))
            idleMain()
            val activity = controller.recreate().get()
            idleMain()
            assertEquals("스타벅스", activity.findViewById<TextView>(R.id.insert_entry_title).text.toString())

            back(activity)
            assertFalse(activity.isFinishing)
            assertEquals(BankNotificationReviewActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
            assertEquals(1, LocalReviewQueue.count(app))
            // The form is no longer the notification's; what was typed before it is back.
            val typed = if (menu == R.id.menu_transaction_insert) "저녁" else ""
            assertEquals(typed, activity.findViewById<TextView>(R.id.insert_entry_title).text.toString())

            back(activity)
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun back_closesTheDrawerFirst() {
        for (menu in listOf(R.id.menu_transaction_insert, R.id.menu_preference)) {
            val activity = open(menu).get()
            val drawer = activity.findViewById<DrawerLayout>(R.id.drawer_layout)
            val before = page(activity)
            drawer.openDrawer(GravityCompat.START, false)
            idleMain()

            back(activity)
            drawer.computeScroll()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

            assertFalse(activity.isFinishing)
            assertEquals(before, page(activity))
        }
    }

    // -------------------- floating button --------------------

    @Test
    fun theButton_leadsToTheEntryForm_fromEveryPage() {
        for (menu in reports) {
            val activity = open(menu).get()
            assertEquals("거래 입력", button(activity).contentDescription)
            press(activity)
            assertTrue("$menu", page(activity) is TransactionInsertFragment)
        }
    }

    @Test
    fun theButton_onTheEntryForm_leadsToTheList() {
        val activity = open().get()
        assertEquals("거래 목록", button(activity).contentDescription)
        press(activity)
        assertTrue(page(activity) is TransactionListFragment)
    }

    @Test
    fun pagesTheUserChose_areStillVisitedInOrder() {
        prefs.edit().putStringSet(
            SettingsFragment.KEY_FLOATING_BUTTON,
            setOf("1menu_transaction_insert", "4menu_saving", "8menu_expense")
        ).commit()
        val activity = open().get()

        press(activity)
        assertTrue(page(activity) is SavingStateSummaryFragment)
        press(activity)
        assertTrue(page(activity) is ExpenseSummaryFragment)
        press(activity)
        assertTrue(page(activity) is TransactionInsertFragment)
    }

    private val formerDefault = setOf(
        "1menu_transaction_insert", "2menu_transaction_list", "4menu_saving",
        "5menu_debt", "7menu_income", "8menu_expense"
    )

    /** The settings screen stores the default as if it had been chosen. */
    @Test
    fun theFormerDefault_givesWayToTheNewOne_once() {
        prefs.edit().putStringSet(SettingsFragment.KEY_FLOATING_BUTTON, formerDefault).commit()
        app.onCreate()
        assertEquals(
            setOf("1menu_transaction_insert", "2menu_transaction_list"),
            prefs.getStringSet(SettingsFragment.KEY_FLOATING_BUTTON, null)
        )

        // Chosen after that, it is the user's own.
        prefs.edit().putStringSet(SettingsFragment.KEY_FLOATING_BUTTON, formerDefault).commit()
        app.onCreate()
        assertEquals(formerDefault, prefs.getStringSet(SettingsFragment.KEY_FLOATING_BUTTON, null))
    }

    @Test
    fun aChoiceOfTheUser_staysAsItIs() {
        val own = formerDefault - "5menu_debt"
        prefs.edit().putStringSet(SettingsFragment.KEY_FLOATING_BUTTON, own).commit()
        app.onCreate()
        assertEquals(own, prefs.getStringSet(SettingsFragment.KEY_FLOATING_BUTTON, null))
    }

    /** Form and list are one screen there: the button had nowhere to go. */
    @Test
    @Config(qualifiers = "ko-sw700dp-w750dp-h800dp")
    fun onALargeScreen_theButtonGivesWay_whereItLeadsNowhere() {
        val activity = open().get()
        assertTrue(page(activity) is TransactionPairFragment)
        assertNotEquals(View.VISIBLE, button(activity).visibility)
        val submit = activity.findViewById<View>(R.id.btn_submit)
        assertEquals(0, (submit.layoutParams as ViewGroup.MarginLayoutParams).marginEnd)

        val report = open(R.id.menu_income).get()
        assertEquals(View.VISIBLE, button(report).visibility)
        press(report)
        assertTrue(page(report) is TransactionPairFragment)
        assertNotEquals(View.VISIBLE, button(report).visibility)
    }

    /** With more pages chosen it passes over the ones already in view. */
    @Test
    @Config(qualifiers = "ko-sw700dp-w750dp-h800dp")
    fun onALargeScreen_everyPressShowsAnotherScreen() {
        prefs.edit().putStringSet(SettingsFragment.KEY_FLOATING_BUTTON, formerDefault).commit()
        val activity = open().get()
        press(activity)
        assertTrue(page(activity) is SavingDebtPairFragment)
        press(activity)
        assertTrue(page(activity) is IncomeExpensePairFragment)
        press(activity)
        assertTrue(page(activity) is TransactionPairFragment)
    }

    // -------------------- titles --------------------

    @Test
    fun everyPage_saysWhatItIs() {
        val titles = mapOf(
            R.id.menu_transaction_insert to "거래 입력", R.id.menu_transaction_list to "거래 목록",
            R.id.menu_financial_overview to "자산부채", R.id.menu_saving to "자산", R.id.menu_debt to "부채",
            R.id.menu_income_expense_overview to "비용수익", R.id.menu_income to "수익",
            R.id.menu_expense to "지출", R.id.menu_preference to "설정"
        )
        for ((menu, expected) in titles) {
            val controller = open(menu)
            assertEquals(expected, title(controller.get()))
            assertEquals(expected, title(controller.recreate().get()))
        }
    }

    @Test
    fun reports_sayWhichDaysTheyCover() {
        val dec22 = java.util.GregorianCalendar(2026, 11, 22, 12, 0).timeInMillis
        val dec1 = java.util.GregorianCalendar(2026, 11, 1, 12, 0).timeInMillis
        assertEquals("12월 22일 기준", PageTitle.period(app, R.id.menu_saving, dec22))
        assertEquals("12월 1일 ~ 22일", PageTitle.period(app, R.id.menu_expense, dec22))
        assertEquals("12월 1일", PageTitle.period(app, R.id.menu_expense, dec1))
        assertNull(PageTitle.period(app, R.id.menu_transaction_insert, dec22))

        val activity = open(R.id.menu_expense).get()
        assertEquals(PageTitle.period(app, R.id.menu_expense, System.currentTimeMillis()), period(activity))
        back(activity)
        assertNull(period(activity))
    }

    @Test
    @Config(qualifiers = "en")
    fun reports_sayWhichDaysTheyCover_inEnglish() {
        val dec22 = java.util.GregorianCalendar(2026, 11, 22, 12, 0).timeInMillis
        assertEquals("As of Dec 22", PageTitle.period(app, R.id.menu_saving, dec22))
        assertEquals("Dec 1 – 22", PageTitle.period(app, R.id.menu_expense, dec22))
    }

    @Test
    @Config(qualifiers = "ko-sw700dp-w750dp-h800dp")
    fun aPairOfPages_isCalledByWhatTheyShare() {
        assertEquals("거래", title(open(R.id.menu_transaction_list).get()))
        assertEquals("자산부채", title(open(R.id.menu_debt).get()))
        assertEquals("비용수익", title(open(R.id.menu_income).get()))
    }

    /** Left open overnight, a report still showed yesterday's figures. */
    @Test
    fun aReportOfAnotherDay_isFetchedAgain_andTheEntryFormIsLeftAlone() {
        for ((menu, fresh) in listOf(R.id.menu_expense to true, R.id.menu_transaction_insert to false)) {
            val controller = open(menu)
            val before = page(controller.get())
            controller.pause().stop()
            controller.get().shownOnDay = "20200101"
            controller.restart().start().resume()
            idleMain()
            if (fresh) assertNotSame(before, page(controller.get())) else assertEquals(before, page(controller.get()))
        }
    }

    // -------------------- settings --------------------

    /** On a phone a settings page lies over the list of them: Back uncovers the list first. */
    @Test
    fun back_onASettingsPage_goesToTheListOfSettingsFirst() {
        val activity = open(R.id.menu_preference).get()
        val host = page(activity) as SettingsHostFragment
        val headers = host.childFragmentManager.fragments.filterIsInstance<PreferenceFragmentCompat>()
            .first { it is SettingsHostFragment.SettingsHeadersFragment }
        host.onPreferenceStartFragment(headers, headers.preferenceScreen.getPreference(0))
        idleMain()
        org.junit.Assume.assumeTrue("the panes slide here", host.slidingPaneLayout.isOpen)

        back(activity)
        assertTrue(page(activity) is SettingsHostFragment)
    }
}
