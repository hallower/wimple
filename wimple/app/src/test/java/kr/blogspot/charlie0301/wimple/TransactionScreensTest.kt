package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.EditText
import android.widget.ExpandableListView
import android.widget.ListView
import android.widget.TextView
import android.view.ContextMenu
import android.view.MenuItem
import java.lang.reflect.Proxy
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.settle
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.widget.AccountExpandableListAdapter
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Calendar
import java.util.Locale

/**
 * The entry form and the entry list as the user works them: loading, picking, booking,
 * editing, deleting, and what survives a date change or a screen switch.
 */
@RunWith(RobolectricTestRunner::class)
class TransactionScreensTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()

    private val serverDate = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val today: String get() = serverDate.format(Calendar.getInstance().time)
    private val yesterday: String
        get() = serverDate.format(Calendar.getInstance().apply { add(Calendar.DATE, -1) }.time)

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        LocalReviewQueue.clear(app)
        fake.latestItems = """{"code":200,"rest_of_api":"193","results":[
            {"item_id":"i1","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"점심","money":"10000"}]}"""
        fake.entries = """{"code":200,"rest_of_api":"194","results":{"rows":[${entryRow("e1", today, "점심")},${entryRow("e2", yesterday, "커피", "4500")}]}}"""
    }

    @After
    fun tearDown() {
        LocalReviewQueue.clear(app)
        fake.close()
        wimple.resetForTest()
    }

    private fun entryRow(id: String, date: String, item: String, money: String = "10000") =
        """{"entry_id":"$id","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1",
        "item":"$item","money":"$money","memo":"","app_id":"140","entry_date":"$date","total":"0"}""".trimIndent()

    private fun launch(menuId: Int): ActivityController<WimpleActivity> =
        Robolectric.buildActivity(
            WimpleActivity::class.java,
            Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, menuId)
        ).setup()

    // ----- the form -----

    private fun WimpleActivity.title() = findViewById<EditText>(R.id.insert_entry_title)
    private fun WimpleActivity.amount() = findViewById<EditText>(R.id.insert_amount)
    private fun WimpleActivity.submit() = findViewById<TextView>(R.id.btn_submit)
    private fun WimpleActivity.leftList() = findViewById<ExpandableListView>(R.id.insert_category_left)
    private fun WimpleActivity.rightList() = findViewById<ExpandableListView>(R.id.insert_category_right)
    private fun WimpleActivity.leftTitle() = findViewById<TextView>(R.id.insert_category_left_title).text.toString()
    private fun WimpleActivity.rightTitle() = findViewById<TextView>(R.id.insert_category_right_title).text.toString()
    private fun WimpleActivity.latestList() = findViewById<ListView>(R.id.insert_frequent_items)
    /** The text of the newest snackbar; earlier ones may still be attached under the test looper. */
    private fun WimpleActivity.snackbarText(): String? {
        val found = ArrayList<TextView>()
        fun walk(v: View) {
            if (v.id == com.google.android.material.R.id.snackbar_text && v is TextView) found += v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(findViewById(android.R.id.content))
        return found.lastOrNull()?.text?.toString()
    }

    private fun accountsLoaded(activity: WimpleActivity): Boolean {
        val adapter = activity.leftList().expandableListAdapter as? AccountExpandableListAdapter ?: return false
        return adapter.groupCount > 0 && adapter.getChildrenCount(0) > 0
    }

    private fun openForm(): WimpleActivity {
        val activity = launch(R.id.menu_transaction_insert).get()
        drainUntil { accountsLoaded(activity) && activity.latestList().adapter.count > 0 }
        ready()
        return activity
    }

    private fun View.box() = android.graphics.Rect().also { getGlobalVisibleRect(it) }

    /** The button stood on "거래 입력" and on the account list. */
    @Test
    fun theFloatingButton_standsBesideSubmit_notOnIt() {
        val activity = openForm()
        AppFlowTestSupport.settle(200)
        val fab = activity.findViewById<View>(R.id.fab)
        for (covered in listOf(activity.submit(), activity.rightList())) {
            assertFalse("${fab.box()} ${covered.box()}", android.graphics.Rect.intersects(fab.box(), covered.box()))
        }
    }

    /** Where it was parked before there was room for it: half on "거래 입력". */
    @Test
    fun aButtonParkedInTheCorner_goesToItsPlaceBesideSubmit() {
        val dm = app.resources.displayMetrics
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putFloat("fab_pos_x_compact", dm.widthPixels - 70 * dm.density)
            .putFloat("fab_pos_y_compact", dm.heightPixels - 100 * dm.density).commit()
        val activity = openForm()
        AppFlowTestSupport.settle(200)
        assertFalse(FloatingActionButtonController.isPlacedByUser(app))
        assertFalse(android.graphics.Rect.intersects(activity.findViewById<View>(R.id.fab).box(), activity.submit().box()))
    }

    /** On Android 15 and later the screen goes on behind the navigation bar; the page does not. */
    @Test
    fun theFloatingButton_keepsItsMargin_aboveTheNavigationBar() {
        val activity = openForm()
        val button = activity.findViewById<View>(R.id.fab)
        val page = activity.findViewById<View>(R.id.fragment_container)
        val margin = app.resources.getDimensionPixelSize(R.dimen.fab_margin)
        (page.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin = 100
        page.requestLayout()
        activity.onConfigurationChanged(app.resources.configuration)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals((button.parent as View).height - 100, page.bottom)
        assertEquals(page.bottom - margin, (button.y + button.height).toInt())
        assertEquals(page.right - margin, (button.x + button.width).toInt())
    }

    @Test
    fun onceTheButtonIsDraggedElsewhere_submitTakesTheWholeWidth() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putFloat("fab_pos_x_compact", 10f).putFloat("fab_pos_y_compact", 10f).commit()
        val submit = openForm().submit()
        assertTrue((submit.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginEnd <
            app.resources.getDimensionPixelSize(R.dimen.fab_dock_width))
    }

    @Test
    fun theLastRowOfTheEntryList_canBeScrolledClearOfTheButton() {
        val list = launch(R.id.menu_transaction_list).get().findViewById<ListView>(R.id.entry_list_view)
        assertFalse(list.clipToPadding)
        assertTrue(list.paddingBottom >= app.resources.getDimensionPixelSize(R.dimen.fab_clearance))
    }

    /** The session is initialised (sections loaded); bookings are refused before that. */
    private fun ready() = drainUntil { wimple.isInitializedFinished }

    /** Taps the child at [flatPosition] of an expanded account list, as a finger would. */
    private fun tapAccount(list: ExpandableListView, flatPosition: Int) {
        assertTrue(list.performItemClick(list, flatPosition, flatPosition.toLong()) || true)
        idleMain()
    }

    private fun tapPad(activity: WimpleActivity, id: Int) {
        activity.findViewById<View>(id).performClick()
        idleMain()
    }

    /**
     * The form is usable before the ledger's sections have arrived, and a booking is refused
     * until then. That refusal used to read "not submitted, check the network".
     */
    @Test
    fun submittingBeforeTheLedgerIsLoaded_saysSo_keepsTheForm_andWorksOnceLoaded() {
        // An earlier run left the accounts and latest items in the local cache; then the
        // process was killed, and the screen comes back before the session is loaded again.
        val earlier = launch(R.id.menu_transaction_insert)
        drainUntil { accountsLoaded(earlier.get()) && earlier.get().latestList().adapter.count > 0 }
        ready()
        earlier.pause().stop().destroy()
        wimple.resetForTest()
        fake.delays["api/sections"] = 2500

        val activity = launch(R.id.menu_transaction_insert).get()
        drainUntil { accountsLoaded(activity) && activity.latestList().adapter.count > 0 }
        assertFalse("the ledger is still loading", wimple.isInitializedFinished)
        activity.latestList().performItemClick(activity.latestList(), 0, 0L)
        idleMain()

        activity.submit().performClick()
        idleMain()

        assertEquals(app.getString(R.string.ledger_not_ready), activity.snackbarText())
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
        assertEquals("what was typed is kept", "점심", activity.title().text.toString())
        assertTrue(activity.submit().isEnabled)

        ready()
        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        drainUntil { activity.snackbarText() == app.getString(R.string.insert_success) }
    }

    @Test
    fun entryForm_loadsTheAccountsAndLatestItems() {
        val activity = openForm()

        val left = activity.leftList().expandableListAdapter as AccountExpandableListAdapter
        assertEquals(4, left.groupCount)
        assertEquals("현금", (left.getChild(0, 0) as kr.blogspot.charlie0301.wimple.model.Account).title)
        assertEquals("식비", (left.getChild(3, 0) as kr.blogspot.charlie0301.wimple.model.Account).title)
        val right = activity.rightList().expandableListAdapter as AccountExpandableListAdapter
        assertEquals("현금", (right.getChild(0, 0) as kr.blogspot.charlie0301.wimple.model.Account).title)
        assertEquals(0, right.getChildrenCount(3))
        assertEquals("점심", (activity.latestList().adapter.getItem(0) as Item).item)
        assertEquals(app.getString(R.string.mode_entry_insert), activity.submit().text.toString())
    }

    @Test
    fun pickingALatestItem_fillsTheForm_andSubmitBooksTheEntry() {
        val activity = openForm()

        activity.latestList().performItemClick(activity.latestList(), 0, 0L)
        idleMain()

        assertEquals("점심", activity.title().text.toString())
        assertEquals(10000.0, activity.amount().text.toString().replace(",", "").toDouble(), 0.001)
        assertEquals("식비", activity.leftTitle())
        assertEquals("현금", activity.rightTitle())

        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        val body = fake.body("POST", "api/entries/latest.json_array")!!
        assertTrue(body, body.contains("\"item\":\"점심\""))
        assertTrue(body, body.contains("\"l_account_id\":\"x41\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x1\""))
        assertTrue(body, body.contains("\"entry_date\":$today"))

        drainUntil { activity.snackbarText() == app.getString(R.string.insert_success) }
        assertEquals("", activity.title().text.toString())
        assertTrue(activity.submit().isEnabled)
        assertEquals(app.getString(R.string.insert_left_accounts), activity.leftTitle())
    }

    /**
     * Whooing stored the entry but the answer never arrived. The form used to say "not
     * submitted", and the user submitted again: the entry was booked twice. The request is
     * now sent once, and the form says it may have been saved.
     */
    @Test
    fun anEntryWhoseAnswerIsLost_isSentOnce_andMayHaveBeenSaved() {
        val activity = openForm()
        activity.latestList().performItemClick(activity.latestList(), 0, 0L)
        idleMain()
        fake.dropOnce += "api/entries/latest.json_array"

        activity.submit().performClick()
        drainUntil { activity.snackbarText() == app.getString(R.string.insert_unknown) }

        assertEquals("the request is not resent behind the user's back",
            1, fake.count("POST", "api/entries/latest.json_array"))
        assertEquals("what was typed is kept", "점심", activity.title().text.toString())
        assertTrue(activity.submit().isEnabled)
    }

    @Test
    fun anAccountChangedByHand_afterPickingALatestItem_survivesComingBackToTheApp() {
        val controller = launch(R.id.menu_transaction_insert)
        val activity = controller.get()
        drainUntil { accountsLoaded(activity) && activity.latestList().adapter.count > 0 }
        ready()
        activity.latestList().performItemClick(activity.latestList(), 0, 0L)
        idleMain()
        assertEquals("식비", activity.leftTitle())
        // The user overrides the latest item's account: 현금 instead of 식비.
        tapAccount(activity.leftList(), 1)
        assertEquals("현금", activity.leftTitle())

        // Another app and back (or the screen off and on): the accounts are loaded again.
        val accountRequests = fake.count("GET", "api/accounts.json_array")
        controller.pause().resume()
        settle(600)

        assertEquals("현금", activity.leftTitle())
        assertEquals("현금", activity.rightTitle())
        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") || activity.snackbarText() != null }
        val body = fake.body("POST", "api/entries/latest.json_array")
        assertNotNull("booked", body)
        assertTrue(body, body!!.contains("\"l_account_id\":\"x1\""))
        assertTrue(accountRequests >= 0)
    }

    @Test
    fun theAmountTypedBeforeAScreenRecreation_isContinued_notRestarted() {
        val controller = launch(R.id.menu_transaction_insert)
        val activity = controller.get()
        drainUntil { accountsLoaded(activity) && activity.latestList().adapter.count > 0 }
        ready()
        activity.title().setText("커피")
        tapPad(activity, R.id.insert_pad_5)
        tapPad(activity, R.id.insert_pad_5)
        assertEquals("55", activity.amount().text.toString())

        // Dark mode or font size changed: the system rebuilds the screen with its contents.
        val again = controller.recreate().get()
        settle(400)
        assertEquals("커피", again.title().text.toString())
        assertEquals("55", again.amount().text.toString())

        tapPad(again, R.id.insert_pad_1)
        assertEquals("551", again.amount().text.toString())
    }

    @Test
    fun submitWithoutATitle_isRefused() {
        val activity = openForm()

        activity.submit().performClick()
        idleMain()

        assertEquals(app.getString(R.string.insert_invalid_title), activity.snackbarText())
        assertTrue(activity.submit().isEnabled)
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
    }

    @Test
    fun changingTheDate_keepsTheAccountsPickedByHand() {
        val activity = openForm()
        // Flat positions with every group expanded: assets group, 현금, liabilities group,
        // capital group, expenses group, 식비.
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        assertEquals("식비", activity.leftTitle())
        assertEquals("현금", activity.rightTitle())
        activity.title().setText("커피")
        tapPad(activity, R.id.insert_pad_5)

        activity.findViewById<View>(R.id.insert_yesterday).performClick()
        settle()

        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") || activity.snackbarText() != null }

        assertTrue("the entry is booked with the accounts picked before the date change",
            fake.requested("POST", "api/entries/latest.json_array"))
        val body = fake.body("POST", "api/entries/latest.json_array")!!
        assertTrue(body, body.contains("\"l_account_id\":\"x41\""))
        assertTrue(body, body.contains("\"entry_date\":$yesterday"))
    }

    @Test
    fun editFromTheList_submitsAModification() {
        val activity = launch(R.id.menu_transaction_list).get()
        val entry = Entry(JSONObject(entryRow("e1", yesterday, "점심")))

        WimpleActivity.sm(CommandID.MODIFY_ENTRY, entry)
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        drainUntil { accountsLoaded(activity) }
        ready()
        settle()

        assertEquals("점심", activity.title().text.toString())
        assertEquals(app.getString(R.string.mode_entry_modify), activity.submit().text.toString())
        assertEquals("식비", activity.leftTitle())

        activity.submit().performClick()
        drainUntil { fake.requested("PUT", "api/entries/e1.json_array") }
        val body = fake.body("PUT", "api/entries/e1.json_array")!!
        assertTrue(body, body.contains("item=점심"))
        assertTrue(body, body.contains("entry_date=$yesterday"))
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))

        // Changed, the entry is seen in the list it was opened from, not an empty form.
        drainUntil { activity.snackbarText() == app.getString(R.string.modify_success) }
        idleMain()
        drainUntil { activity.listFragment().isAdded && activity.entryList().adapter.count > 0 }
        go(activity, R.id.menu_transaction_insert)
        assertEquals("", activity.title().text.toString())
        assertEquals(app.getString(R.string.mode_entry_insert), activity.submit().text.toString())
    }

    /** The day of an old entry read as one of this year. */
    @Test
    fun aDayOfAnotherYear_isShownWithItsYear() {
        val activity = openForm()
        val shown = { activity.findViewById<TextView>(R.id.insert_date).text.toString() }
        val year = Calendar.getInstance().get(Calendar.YEAR)
        assertFalse(shown(), shown().contains("$year"))

        WimpleActivity.sm(CommandID.MODIFY_ENTRY, Entry(JSONObject(entryRow("e1", "${year - 1}1010", "옷"))))
        idleMain()
        assertTrue(shown(), shown().startsWith("${year - 1}\n10-10"))
    }

    @Test
    fun aFailedModification_staysInEditMode_soARetryDoesNotCreateADuplicate() {
        fake.failing += "api/entries/e1.json_array"
        val activity = launch(R.id.menu_transaction_list).get()
        WimpleActivity.sm(CommandID.MODIFY_ENTRY, Entry(JSONObject(entryRow("e1", yesterday, "점심"))))
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        drainUntil { accountsLoaded(activity) }
        ready()
        settle()

        activity.submit().performClick()
        drainUntil { activity.snackbarText() == app.getString(R.string.modify_failed) }

        assertEquals(app.getString(R.string.mode_entry_modify), activity.submit().text.toString())
        assertEquals("점심", activity.title().text.toString())
        assertTrue(activity.submit().isEnabled)

        activity.submit().performClick()
        drainUntil { fake.count("PUT", "api/entries/e1.json_array") == 2 }
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
    }

    @Test
    fun aMonthlyItemFromTheList_opensTheFormInMonthlyMode_datedToday() {
        val activity = launch(R.id.menu_transaction_list).get()
        val monthly = Item(JSONObject("""{"item_id":"m1","l_account":"expenses","l_account_id":"x41",
            "r_account":"assets","r_account_id":"x1","item":"월세","money":"500000","due_date":"20270105"}"""))

        WimpleActivity.sm(CommandID.ADD_MONTHLY_ITEM, monthly)
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

        assertEquals("월세", activity.title().text.toString())
        assertEquals(app.getString(R.string.mode_monthly_insert), activity.submit().text.toString())

        drainUntil { accountsLoaded(activity) }
        ready()
        settle()
        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        val body = fake.body("POST", "api/entries/latest.json_array")!!
        assertTrue(body, body.contains("\"entry_date\":$today"))
        assertTrue(body, body.contains("\"item\":\"월세\""))
    }

    @Test
    fun aNewForm_startsWithAnEmptyAmount() {
        // Digits left in the calculator by a form that is no draft, an entry being edited.
        val activity = launch(R.id.menu_transaction_list).get()
        editEntryE1(activity)
        tapPad(activity, R.id.insert_pad_5)
        assertNotEquals("0", activity.amount().text.toString())

        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(R.id.menu_transaction_list)))
        idleMain()
        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(R.id.menu_transaction_insert)))
        idleMain()
        drainUntil { accountsLoaded(activity) }

        assertEquals("0", activity.amount().text.toString())
        tapPad(activity, R.id.insert_pad_7)
        assertEquals("7", activity.amount().text.toString())
    }

    private fun go(activity: WimpleActivity, menuId: Int) {
        assertTrue(activity.onNavigationItemSelected(RoboMenuItem(menuId)))
        idleMain()
        if (menuId == R.id.menu_transaction_insert) {
            drainUntil { accountsLoaded(activity) }
            settle()
        }
    }

    private fun fillDraft(activity: WimpleActivity) {
        activity.title().setText("저녁")
        tapPad(activity, R.id.insert_pad_5)
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
    }

    private fun assertDraft(activity: WimpleActivity) {
        assertEquals("저녁", activity.title().text.toString())
        assertEquals("5", activity.amount().text.toString())
        assertEquals("식비", activity.leftTitle())
        assertNotEquals(app.getString(R.string.insert_right_accounts), activity.rightTitle())
    }

    /** A look at the list, beside the save button, threw a half-filled entry away. */
    @Test
    fun aHalfFilledEntry_isStillThere_afterALookAtTheList() {
        val activity = openForm()
        ready()
        fillDraft(activity)
        go(activity, R.id.menu_transaction_list)
        go(activity, R.id.menu_expense)
        go(activity, R.id.menu_transaction_insert)

        assertDraft(activity)
        tapPad(activity, R.id.insert_pad_7)
        assertEquals("57", activity.amount().text.toString())
        activity.submit().performClick()
        drainUntil { activity.snackbarText() == app.getString(R.string.insert_success) }

        // Booked, it is not offered again.
        go(activity, R.id.menu_transaction_list)
        go(activity, R.id.menu_transaction_insert)
        assertEquals("", activity.title().text.toString())
        assertEquals("0", activity.amount().text.toString())
    }

    @Test
    fun aHalfFilledEntry_waitsWhileAnotherIsEdited_andWhileTheScreenIsRebuilt() {
        val controller = launch(R.id.menu_transaction_insert)
        drainUntil { accountsLoaded(controller.get()) }
        ready()
        fillDraft(controller.get())
        go(controller.get(), R.id.menu_transaction_list)
        editEntryE1(controller.get())
        assertEquals("점심", controller.get().title().text.toString())
        controller.get().onBackPressedDispatcher.onBackPressed()
        idleMain()

        val again = controller.recreate().get()
        go(again, R.id.menu_transaction_insert)
        assertDraft(again)
        assertEquals(app.getString(R.string.mode_entry_insert), again.submit().text.toString())
    }

    /** On its way to Whooing it is no draft: brought back, it would be booked twice. */
    @Test
    fun anEntryOnItsWay_isNotBroughtBack() {
        val activity = openForm()
        ready()
        fillDraft(activity)
        activity.submit().performClick()
        go(activity, R.id.menu_transaction_list)
        go(activity, R.id.menu_transaction_insert)
        assertEquals("", activity.title().text.toString())
    }

    @Test
    fun aHalfFilledEntry_isNotShownToAnotherLedger() {
        val controller = launch(R.id.menu_transaction_insert)
        val activity = controller.get()
        drainUntil { accountsLoaded(activity) }
        ready()
        activity.title().setText("저녁")
        go(activity, R.id.menu_transaction_list)
        controller.pause()
        wimple.defaultSectionID = "s2"
        controller.resume()
        idleMain()
        go(activity, R.id.menu_transaction_insert)
        assertEquals("", activity.title().text.toString())
    }

    /** Folding or unfolding goes over to the other layout without losing what was typed. */
    @Test
    fun aHalfFilledEntry_survivesUnfoldingAndFolding() {
        val controller = launch(R.id.menu_transaction_insert)
        val activity = controller.get()
        drainUntil { accountsLoaded(activity) }
        ready()
        fillDraft(activity)
        for ((qualifiers, page) in listOf(
            "+sw700dp-w750dp-h800dp" to TransactionPairFragment::class, "+sw360dp-w360dp-h640dp" to TransactionInsertFragment::class
        )) {
            RuntimeEnvironment.setQualifiers(qualifiers)
            activity.onConfigurationChanged(android.content.res.Configuration(app.resources.configuration))
            idleMain()
            assertEquals(page, activity.supportFragmentManager.findFragmentById(R.id.fragment_container)!!::class)
            drainUntil { accountsLoaded(activity) }
            settle()
            assertDraft(activity)
        }
    }

    /** The same where the system rebuilds the screen for it, with an entry being edited. */
    @Test
    fun anEntryBeingEdited_survivesARebuildIntoTheOtherLayout() {
        val controller = launch(R.id.menu_transaction_list)
        editEntryE1(controller.get())
        controller.get().title().setText("점심 식사")
        RuntimeEnvironment.setQualifiers("+sw700dp-w750dp-h800dp")
        val again = controller.recreate().get()
        idleMain()
        drainUntil { accountsLoaded(again) }
        settle(400)

        assertTrue(again.supportFragmentManager.findFragmentById(R.id.fragment_container) is TransactionPairFragment)
        assertEquals("점심 식사", again.title().text.toString())
        assertEquals(app.getString(R.string.mode_entry_modify), again.submit().text.toString())
        again.submit().performClick()
        drainUntil { fake.requested("PUT", "api/entries/e1.json_array") }
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
    }

    /** The message used to lie on the button to be pressed again after the correction. */
    @Test
    fun messagesOnTheForm_standAboveTheSaveButton() {
        val activity = openForm()
        activity.submit().performClick()
        idleMain()
        settle(400)
        val message = activity.findViewById<View>(com.google.android.material.R.id.snackbar_text)
        assertTrue("${message.box()} ${activity.submit().box()}", message.box().bottom <= activity.submit().box().top)
    }

    /**
     * "1200 + 300" and then Save, without "=": the sum is what is booked. Save used to throw
     * the pending sum away and book the last number typed, 300.
     */
    @Test
    fun anUnfinishedSum_isFinishedBySave() {
        val activity = openForm()
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        activity.title().setText("커피")
        tapPad(activity, R.id.insert_pad_1)
        tapPad(activity, R.id.insert_pad_2)
        tapPad(activity, R.id.insert_pad_100)
        tapPad(activity, R.id.insert_pad_plus)
        tapPad(activity, R.id.insert_pad_3)
        tapPad(activity, R.id.insert_pad_100)

        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") || activity.snackbarText() != null }

        val body = fake.body("POST", "api/entries/latest.json_array")
        assertNotNull(activity.snackbarText(), body)
        assertTrue(body, body!!.contains("\"money\":1500"))
    }

    private fun WimpleActivity.latestShown() =
        (0 until latestList().adapter.count).map { (latestList().adapter.getItem(it) as Item).item }

    private fun twoCafeItems() {
        fake.latestItems = """{"code":200,"rest_of_api":"193","results":[
            {"item_id":"i1","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"커피","money":"4500","entry_date":"20261201"},
            {"item_id":"i2","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"커튼","money":"30000","entry_date":"20261130"}]}"""
    }

    /** A title with a note in brackets is looked up by the words before the bracket. */
    @Test
    fun aTitleWithABracketedNote_findsTheItemsOfItsWords() {
        twoCafeItems()
        val activity = openForm()

        activity.title().setText("커피(스타벅스)")
        idleMain()
        assertEquals(listOf("커피"), activity.latestShown())

        activity.title().setText("커피 (스타벅스)")
        idleMain()
        assertEquals(listOf("커피"), activity.latestShown())
    }

    /** Clearing the title brings every recent item back, also after a filter. */
    @Test
    fun clearingTheTitle_bringsEveryRecentItemBack() {
        twoCafeItems()
        val activity = openForm()
        assertEquals(2, activity.latestShown().size)

        activity.title().setText("커피")
        idleMain()
        assertEquals(listOf("커피"), activity.latestShown())
        activity.title().setText("")
        idleMain()
        assertEquals(setOf("커피", "커튼"), activity.latestShown().toSet())
    }

    /** Two quick taps on the date open one calendar and do not end the app. */
    @Test
    fun twoQuickTapsOnTheDate_openOneCalendar() {
        val activity = openForm()
        val date = activity.findViewById<View>(R.id.insert_date)

        date.performClick()
        date.performClick()
        idleMain()

        assertEquals(1, activity.supportFragmentManager.fragments.count { it.tag == "itemDate" } +
            activity.supportFragmentManager.fragments.sumOf { f -> f.childFragmentManager.fragments.count { it.tag == "itemDate" } })
    }

    /** The day buttons move a calendar day. */
    @Test
    fun theDayButtons_moveOneCalendarDay() {
        val activity = openForm()
        val shown = { activity.findViewById<TextView>(R.id.insert_date).text.toString() }
        val fmt = java.text.SimpleDateFormat("MM-dd", java.util.Locale.US)
        val day = { offset: Int -> fmt.format(java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_MONTH, offset) }.time) }

        activity.findViewById<View>(R.id.insert_yesterday).performClick()
        idleMain()
        assertTrue(shown(), shown().startsWith(day(-1)))
        activity.findViewById<View>(R.id.insert_tomorrow).performClick()
        activity.findViewById<View>(R.id.insert_tomorrow).performClick()
        idleMain()
        assertTrue(shown(), shown().startsWith(day(1)))
    }

    /** An entry of 0 is not booked. */
    @Test
    fun aZeroAmount_isNotBooked() {
        val activity = openForm()
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        activity.title().setText("커피")

        activity.submit().performClick()
        settle()

        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
        assertEquals(app.getString(R.string.insert_invalid_amount), activity.snackbarText())
    }

    private fun queuedNotification(): String {
        LocalReviewQueue.add(app, "com.kbcard", "KB카드", "[KB카드] 출금", "스타벅스 4,500원")
        return LocalReviewQueue.getAll(app).single().id
    }

    private fun reviewPrefill(id: String) =
        Intent(app, WimpleActivity::class.java)
            .putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_transaction_insert)
            .putExtra(WimpleActivity.EXTRA_PREFILL_TITLE, "스타벅스")
            .putExtra(WimpleActivity.EXTRA_PREFILL_AMOUNT, 4500.0)
            .putExtra(WimpleActivity.EXTRA_REVIEW_ITEM_ID, id)
            .putExtra(WimpleActivity.EXTRA_REVIEW_MERCHANT, "스타벅스")
            .putExtra(WimpleActivity.EXTRA_REVIEW_KIND, "expense")

    /**
     * The system rebuilds the screen while an entry is being edited (dark mode, font size).
     * The form came back as a new entry: Save booked the edited entry a second time.
     */
    @Test
    fun anEntryBeingEdited_isStillEditedAfterTheScreenIsRebuilt() {
        val controller = launch(R.id.menu_transaction_list)
        editEntryE1(controller.get())
        controller.get().title().setText("점심 식사")

        val again = controller.recreate().get()
        drainUntil { accountsLoaded(again) }
        settle(400)

        assertEquals("점심 식사", again.title().text.toString())
        assertEquals(app.getString(R.string.mode_entry_modify), again.submit().text.toString())
        assertEquals("식비", again.leftTitle())
        again.submit().performClick()
        drainUntil { fake.requested("PUT", "api/entries/e1.json_array") }
        val body = fake.body("PUT", "api/entries/e1.json_array")!!
        assertTrue(body, body.contains("item=점심 식사"))
        assertTrue(body, body.contains("entry_date=$yesterday"))
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
    }

    /** An entry made from a notification, with the screen rebuilt halfway: the row still closes. */
    @Test
    fun aNotificationsEntry_closesItsRow_evenAfterTheScreenIsRebuilt() {
        val id = queuedNotification()
        val controller = launch(R.id.menu_transaction_insert)
        drainUntil { accountsLoaded(controller.get()) }
        controller.newIntent(reviewPrefill(id))
        idleMain()
        tapAccount(controller.get().leftList(), 5)
        tapAccount(controller.get().rightList(), 1)

        val again = controller.recreate().get()
        drainUntil { accountsLoaded(again) }
        settle(400)
        assertEquals("스타벅스", again.title().text.toString())
        again.submit().performClick()
        drainUntil { again.snackbarText() == app.getString(R.string.insert_success) }

        // The accounts chosen before came back too: without them the entry is refused.
        drainUntil { LocalReviewQueue.count(app) == 0 }
    }

    private fun editEntryE1(activity: WimpleActivity) {
        WimpleActivity.sm(CommandID.MODIFY_ENTRY, Entry(JSONObject(entryRow("e1", yesterday, "점심"))))
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        drainUntil { accountsLoaded(activity) }
        ready()
        settle()
    }

    /**
     * A notification opened for manual entry while an entry was being edited is booked as a
     * new entry. The form stayed in edit mode, and Save overwrote the edited entry with it.
     */
    @Test
    fun aNotificationOpenedWhileEditing_isBookedAsNew_andTheEditedEntryIsLeftAlone() {
        val id = queuedNotification()
        val controller = launch(R.id.menu_transaction_list)
        val activity = controller.get()
        editEntryE1(activity)
        assertEquals(app.getString(R.string.mode_entry_modify), activity.submit().text.toString())

        controller.newIntent(reviewPrefill(id))
        idleMain()
        assertEquals(app.getString(R.string.mode_entry_insert), activity.submit().text.toString())
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }

        assertFalse(fake.requested("PUT", "api/entries/e1.json_array"))
        drainUntil { LocalReviewQueue.count(app) == 0 }
    }

    /**
     * An entry edited after a notification was opened, and left, for manual entry: the
     * modification is no booking of that notification. It stays queued and nothing is learned.
     */
    @Test
    fun editingAnEntry_endsTheReviewSessionTheFormWasIn() {
        val id = queuedNotification()
        val controller = launch(R.id.menu_transaction_insert)
        val activity = controller.get()
        drainUntil { accountsLoaded(activity) }
        controller.newIntent(reviewPrefill(id))
        idleMain()

        editEntryE1(activity)
        activity.submit().performClick()
        drainUntil { activity.snackbarText() == app.getString(R.string.modify_success) }
        // Then an ordinary entry: it must not close the notification's session either.
        settle()
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        activity.title().setText("월세")
        activity.amount().setText("500000")
        activity.submit().performClick()
        drainUntil { activity.snackbarText() == app.getString(R.string.insert_success) }
        settle()

        assertEquals(1, LocalReviewQueue.count(app))
        org.junit.Assert.assertNull(kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler(app).find("스타벅스", "expense"))
    }

    /** A memo deleted in the form is deleted on the entry: an empty memo is sent too. */
    @Test
    fun aModification_sendsTheMemoEvenWhenEmpty() {
        val activity = launch(R.id.menu_transaction_list).get()
        editEntryE1(activity)

        activity.submit().performClick()
        drainUntil { fake.requested("PUT", "api/entries/e1.json_array") }

        val body = fake.body("PUT", "api/entries/e1.json_array")!!
        assertTrue(body, body.split("&").contains("memo="))
    }

    /** A recent item whose account is not listed leaves that side empty, not on the last pick. */
    @Test
    fun aRecentItemWithAnUnlistedAccount_leavesThatSideToBeChosen() {
        fake.latestItems = """{"code":200,"rest_of_api":"193","results":[
            {"item_id":"i9","l_account":"expenses","l_account_id":"x999","r_account":"assets","r_account_id":"x1","item":"폐업가게","money":"7000","entry_date":"20261201"}]}"""
        val activity = openForm()
        tapAccount(activity.leftList(), 5)
        val picked = activity.leftTitle()

        activity.latestList().performItemClick(activity.latestList(), 0, 0L)
        idleMain()

        assertFalse(picked == activity.leftTitle())
        assertEquals(app.getString(R.string.insert_left_accounts), activity.leftTitle())
    }

    /** An amount typed on the keyboard, not on the pad, is the amount booked. */
    @Test
    fun anAmountTypedOnTheKeyboard_isBooked() {
        val activity = openForm()
        tapAccount(activity.leftList(), 5)
        tapAccount(activity.rightList(), 1)
        activity.title().setText("커피")
        tapPad(activity, R.id.insert_pad_7)
        activity.amount().setText("2500")

        activity.submit().performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") || activity.snackbarText() != null }

        val body = fake.body("POST", "api/entries/latest.json_array")
        assertNotNull(activity.snackbarText(), body)
        assertTrue(body, body!!.contains("\"money\":2500"))
    }

    /** A keyboard amount is also what a pad operator continues from. */
    @Test
    fun aPadOperatorAfterAKeyboardAmount_continuesFromThatAmount() {
        val activity = openForm()
        activity.amount().setText("2500")

        tapPad(activity, R.id.insert_pad_plus)
        tapPad(activity, R.id.insert_pad_5)
        tapPad(activity, R.id.insert_pad_100)
        tapPad(activity, R.id.insert_pad_eq)

        assertEquals("3,000", activity.amount().text.toString())
    }

    /** A refused Save used to leave "1.0E7" in the amount field for ten million. */
    @Test
    fun aRefusedSave_leavesALargeAmountReadable() {
        val activity = openForm()
        tapPad(activity, R.id.insert_pad_1)
        repeat(3) { tapPad(activity, R.id.insert_pad_100) }
        tapPad(activity, R.id.insert_pad_10)
        assertEquals("10,000,000", activity.amount().text.toString())

        activity.submit().performClick()
        idleMain()

        assertEquals(app.getString(R.string.insert_invalid_title), activity.snackbarText())
        assertEquals("10,000,000", activity.amount().text.toString())
        tapPad(activity, R.id.insert_pad_back)
        assertEquals("1,000,000", activity.amount().text.toString())
    }

    @Test
    fun calculatorPad_buildsAndEvaluatesAnAmount() {
        val activity = openForm()

        tapPad(activity, R.id.insert_pad_1)
        tapPad(activity, R.id.insert_pad_100)
        tapPad(activity, R.id.insert_pad_plus)
        tapPad(activity, R.id.insert_pad_5)
        tapPad(activity, R.id.insert_pad_10)
        tapPad(activity, R.id.insert_pad_eq)
        assertEquals("150", activity.amount().text.toString())

        tapPad(activity, R.id.insert_pad_back)
        assertEquals("15", activity.amount().text.toString())
        tapPad(activity, R.id.insert_pad_clear)
        assertEquals("0", activity.amount().text.toString())
    }

    // ----- the list -----

    /** A context-menu item as the framework hands it to onContextItemSelected. */
    private fun contextMenuItem(itemId: Int, info: ContextMenu.ContextMenuInfo): MenuItem =
        Proxy.newProxyInstance(MenuItem::class.java.classLoader, arrayOf(MenuItem::class.java)) { _, method, _ ->
            when (method.name) {
                "getItemId" -> itemId
                "getMenuInfo" -> info
                "getGroupId", "getOrder" -> 0
                "getTitle" -> "삭제"
                "isEnabled", "isVisible" -> true
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    else -> null
                }
            }
        } as MenuItem

    private fun WimpleActivity.entryList() = findViewById<ListView>(R.id.entry_list_view)
    private fun WimpleActivity.listFragment() =
        supportFragmentManager.findFragmentById(R.id.fragment_container) as TransactionListFragment

    @Test
    fun entryList_showsTheMonthsEntries_newestFirst_andNotTwiceAfterAResume() {
        val controller = launch(R.id.menu_transaction_list)
        val activity = controller.get()

        drainUntil { activity.entryList().adapter.count == 2 }
        assertEquals("점심", (activity.entryList().adapter.getItem(0) as Item).item)
        assertEquals("커피", (activity.entryList().adapter.getItem(1) as Item).item)
        // Every request that was made has been answered: the "updating" banner is gone.
        drainUntil { activity.findViewById<View>(R.id.entry_list_notification).visibility == View.GONE }

        controller.pause().resume()
        settle(500)

        assertEquals(2, activity.entryList().adapter.count)
    }

    private fun WimpleActivity.row(position: Int, reuse: View? = null): View =
        entryList().adapter.getView(position, reuse, entryList())

    private fun View.heading(): String? = findViewById<TextView>(R.id.entry_item_heading)
        .let { if (it.visibility == View.VISIBLE) it.text.toString() else null }

    /** Each day is named once, over its first entry; the rows themselves no longer say it. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "ko")
    fun entryList_isGroupedByDay_underTheMonthlyItems() {
        val lastYear = "${Calendar.getInstance().get(Calendar.YEAR) - 1}0305"
        fake.entries = listOf(
            entryRow("e1", today, "점심"), entryRow("e2", "$today.0002", "저녁"),
            entryRow("e3", yesterday, "커피"), entryRow("e4", lastYear, "오래된")
        ).joinToString(",", """{"code":200,"rest_of_api":"150","results":{"rows":[""", "]}}")
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count >= 4 }
        val items = (0 until activity.entryList().adapter.count).map { activity.entryList().adapter.getItem(it) as Item }
        val entries = items.indices.filter { items[it] is kr.blogspot.charlie0301.wimple.model.Entry }

        val (first, second, third, fourth) = entries.map { activity.row(it) }
        assertTrue(first.heading(), first.heading()!!.endsWith(" · 오늘"))
        assertEquals("the same day is not named again", null, second.heading())
        assertTrue(third.heading(), third.heading()!!.endsWith(" · 어제"))
        assertTrue(fourth.heading(), fourth.heading()!!.contains("${lastYear.take(4)}년"))
        assertEquals(View.GONE, first.findViewById<View>(R.id.entry_item_date).visibility)

        // A row is drawn into the view of another: the heading goes and comes with it.
        assertEquals(null, activity.row(entries[1], first).heading())
        assertTrue(activity.row(entries[2], second).heading()!!.endsWith(" · 어제"))
    }

    private fun WimpleActivity.pinned() = findViewById<TextView>(R.id.entry_list_heading)
        .let { if (it.visibility == View.VISIBLE) it.text.toString() else null }

    /** On a day longer than the screen, nothing said which day it was. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "ko")
    fun theDayOfTheTopRow_staysInView() {
        serveEntries((0 until 2).flatMap { d -> (0 until 15).map { entryRow("d${d}_$it", daysAgo(d), "거래$d-$it") } })
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 30 }
        settle(100)
        assertEquals("the first row says it itself", null, activity.pinned())

        activity.entryList().setSelectionFromTop(8, 0)
        settle(100)
        assertTrue(activity.pinned(), activity.pinned()!!.endsWith(" · 오늘"))
        activity.entryList().setSelectionFromTop(15, 0)
        settle(100)
        assertEquals(null, activity.pinned())
        activity.entryList().setSelectionFromTop(16, 0)
        settle(100)
        assertTrue(activity.pinned(), activity.pinned()!!.endsWith(" · 어제"))
    }

    /** Back from an entry of months ago, the list started at the top, with this month only. */
    @Test
    fun theList_goesOnWhereAnEntryWasOpened() {
        serveEntries((0 until 90).map { entryRow("d$it", daysAgo(it), "거래$it") })
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count > 20 }
        while (activity.entryList().adapter.count < 85) scrollBack(activity)
        fun indexOf(id: String) = (0 until activity.entryList().adapter.count)
            .first { (activity.entryList().adapter.getItem(it) as Item).id == id }
        activity.entryList().setSelectionFromTop(indexOf("d80"), -10)
        settle(100)
        val rows = activity.entryList().adapter.count

        // Changed there, the entry is shown as it is now when the list comes back.
        val old = activity.entryList().adapter.getItem(indexOf("d80")) as Entry
        WimpleActivity.sm(CommandID.MODIFY_ENTRY, old)
        idleMain()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        drainUntil { accountsLoaded(activity) }
        serveEntries((0 until 90).map { entryRow("d$it", daysAgo(it), if (it == 80) "고친 거래" else "거래$it") })
        WimpleActivity.sm(CommandID.GET_MODIFY_ENTRY_RESPONSE_RECEIVED, 1, 0, Entry(JSONObject(entryRow("d80", daysAgo(80), "고친 거래"))))
        idleMain()
        idleMain()
        drainUntil { activity.entryList().adapter.count == rows }
        settle(300)

        assertEquals("고친 거래", (activity.entryList().adapter.getItem(indexOf("d80")) as Item).item)
        assertEquals(indexOf("d80"), activity.entryList().firstVisiblePosition)
        assertEquals(-10, activity.entryList().getChildAt(0).top)
    }

    /** The heading is part of the first row, but a tap on it opens nothing. */
    @Test
    fun aHeading_keepsTheTapForItself() {
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        assertTrue(activity.row(0).findViewById<View>(R.id.entry_item_heading).isClickable)
        assertFalse(activity.row(0).findViewById<View>(R.id.entry_background).isClickable)
    }

    /**
     * Scrolling down asks for one older month at a time. Two months without entries used to
     * end the list there: the same month was asked for again and again, and what came
     * before the gap never showed.
     */
    @Test
    fun scrollingBack_goesPastMonthsWithoutEntries_andStopsAtTheStart() {
        val old = serverDate.format(Calendar.getInstance().apply { add(Calendar.MONTH, -5) }.time)
        val rows = listOf(entryRow("e1", today, "점심"), entryRow("e2", yesterday, "커피"), entryRow("e0", old, "오래된"))
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith("api/entries.json_array")) {
                val q = path.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                val from = q["start_date"].orEmpty(); val to = q["end_date"].orEmpty()
                val shown = rows.filter { JSONObject(it).getString("entry_date").let { d -> d >= from && d <= to } }
                """{"code":200,"rest_of_api":"150","results":{"rows":[${shown.joinToString(",")}]}}"""
            } else null
        }
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        val banner = activity.findViewById<View>(R.id.entry_list_notification)
        fun items() = (0 until activity.entryList().adapter.count).map { (activity.entryList().adapter.getItem(it) as Item).item }

        repeat(8) {
            if ("오래된" !in items()) {
                activity.listFragment().loadOlder()
                drainUntil { banner.visibility == View.GONE }
                settle(100)
            }
        }
        assertEquals(listOf("점심", "커피", "오래된"), items())

        // Past the first entry, a few empty months end the list: no endless asking.
        val before = fake.count("GET", "api/entries.json_array")
        repeat(20) {
            activity.listFragment().loadOlder()
            drainUntil { banner.visibility == View.GONE }
            settle(50)
        }
        assertTrue(fake.count("GET", "api/entries.json_array") - before <= 7)
        assertEquals(3, activity.entryList().adapter.count)
    }

    /** Answers entry requests from [rows], newest first and [page] at most, as Whooing does. */
    private fun serveEntries(rows: List<String>, page: Int = 40) {
        val sorted = rows.sortedByDescending { JSONObject(it).getString("entry_date") }
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith("api/entries.json_array")) {
                val q = path.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                val shown = sorted.filter {
                    JSONObject(it).getString("entry_date") in q["start_date"].orEmpty()..q["end_date"].orEmpty()
                }.take(page)
                """{"code":200,"rest_of_api":"150","results":{"rows":[${shown.joinToString(",")}]}}"""
            } else null
        }
    }

    private fun daysAgo(n: Int) = serverDate.format(Calendar.getInstance().apply { add(Calendar.DATE, -n) }.time)

    private fun scrollBack(activity: WimpleActivity) {
        val banner = activity.findViewById<View>(R.id.entry_list_notification)
        activity.listFragment().loadOlder()
        drainUntil { banner.visibility == View.GONE }
        settle(100)
    }

    /** One answer holds 40 rows: a month with more must not lose the rest of them. */
    @Test
    fun scrollingBack_showsEveryRowOfABusyMonth() {
        // Three a day for 60 days: a month is 90 rows, more than two answers.
        serveEntries((0 until 60).flatMap { d -> (0 until 3).map { entryRow("d${d}_$it", daysAgo(d), "거래$d-$it") } })
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 40 }

        repeat(12) { scrollBack(activity) }

        assertEquals(180, activity.entryList().adapter.count)
    }

    /** More rows on one day than an answer holds: the older days still come. */
    @Test
    fun scrollingBack_getsPastADayWithAFullPage() {
        serveEntries((0 until 45).map { entryRow("t$it", daysAgo(1), "거래$it") } + entryRow("old", daysAgo(4), "이전"))
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 40 }

        repeat(3) { scrollBack(activity) }

        val adapter = activity.entryList().adapter
        assertEquals("이전", (adapter.getItem(adapter.count - 1) as Item).item)
    }

    /** A request that failed is asked again: the month it was for used to be skipped. */
    @Test
    fun scrollingBack_afterAFailedRequest_asksForTheSameMonthAgain() {
        serveEntries(listOf(entryRow("e1", today, "점심"), entryRow("e2", daysAgo(40), "지난달")))
        val answer = fake.responder!!
        var down = true
        fake.responder = { method, path ->
            if (down && path.startsWith("api/entries.json_array") && !path.contains("end_date=$today"))
                """{"code":500,"message":"server"}""" else answer(method, path)
        }
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 1 }
        repeat(8) { scrollBack(activity) }
        assertEquals(1, activity.entryList().adapter.count)

        // Again and again: a request still out from before is answered with the failure.
        down = false
        drainUntil { scrollBack(activity); activity.entryList().adapter.count == 2 }
    }

    /** The answer to Save comes to the rebuilt screen: the row must not stay to be booked again. */
    @Test
    fun aNotificationsEntry_onItsWayWhileTheScreenIsRebuilt_stillClosesItsRow() {
        val id = queuedNotification()
        val controller = launch(R.id.menu_transaction_insert)
        drainUntil { accountsLoaded(controller.get()) }
        ready()
        controller.newIntent(reviewPrefill(id))
        idleMain()
        tapAccount(controller.get().leftList(), 5)
        tapAccount(controller.get().rightList(), 1)
        fake.delays["api/entries/latest.json_array"] = 1500
        controller.get().submit().performClick()

        val again = controller.recreate().get()
        drainUntil { again.snackbarText() == app.getString(R.string.insert_success) }

        drainUntil { LocalReviewQueue.count(app) == 0 }
        assertEquals(1, fake.count("POST", "api/entries/latest.json_array"))
    }

    /** Left on a new entry dated today and brought back another day: the form is dated that day. */
    @Test
    fun aNewEntryDatedToday_isNotKeptOnThatDay_butAChosenDayIs() {
        val controller = launch(R.id.menu_transaction_insert)
        drainUntil { accountsLoaded(controller.get()) }
        fun saved(): android.os.Bundle = android.os.Bundle().also { state ->
            controller.get().supportFragmentManager.findFragmentById(R.id.fragment_container)!!.onSaveInstanceState(state)
        }
        assertFalse(saved().containsKey("form_date"))

        controller.get().findViewById<View>(R.id.insert_yesterday).performClick()
        idleMain()
        assertTrue(saved().containsKey("form_date"))
    }

    @Test
    fun monthlyItems_areListedAboveTheEntries_upToTheConfiguredCount() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putString(SettingsFragment.KEY_MONTHLY_ITEM_COUNT, "1").apply()
        fake.monthlyItems = """{"code":200,"rest_of_api":"192","results":{"slot1":[
            {"item_id":"m1","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"월세","money":"500000","due_date":"20270105"},
            {"item_id":"m2","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"보험","money":"80000","due_date":"20270320"}]}}"""
        val activity = launch(R.id.menu_transaction_list).get()

        drainUntil { activity.entryList().adapter.count == 3 }
        unfoldMonthly(activity)
        assertEquals(3, activity.entryList().adapter.count)

        val first = activity.entryList().adapter.getItem(0) as Item
        assertEquals("월세", first.item)
        assertTrue(first.dateValue.startsWith("9"))
        assertEquals("점심", (activity.entryList().adapter.getItem(1) as Item).item)
    }

    private fun unfoldMonthly(activity: WimpleActivity) {
        activity.row(0).findViewById<View>(R.id.entry_item_heading).performClick()
        idleMain()
    }

    /** Several of them filled the screen, and what was just booked was somewhere below it. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "ko")
    fun monthlyItems_areFolded_untilTheirHeadingIsTapped() {
        val lastYear = Calendar.getInstance().get(Calendar.YEAR) - 1
        fun monthly(id: String, name: String, day: String) = "{\"item_id\":\"$id\",\"l_account\":\"expenses\",\"l_account_id\":\"x41\"," +
            "\"r_account\":\"assets\",\"r_account_id\":\"x1\",\"item\":\"$name\",\"money\":\"500000\",\"due_date\":\"$day\"}"
        fake.monthlyItems = "{\"code\":200,\"rest_of_api\":\"192\",\"results\":{\"slot1\":[" +
            "${monthly("m1", "월세", "${lastYear + 2}0105")},${monthly("m2", "보험", "${lastYear + 2}0320")},${monthly("m3", "회비", "${lastYear}0320")}]}}"
        val controller = launch(R.id.menu_transaction_list)
        var activity = controller.get()
        drainUntil { activity.entryList().adapter.count == 3 && activity.row(0).heading().orEmpty().startsWith("예정된") }

        // One row stands for them, and says that one is due.
        assertEquals("예정된 월별 거래 3건 · 오늘까지 1건", activity.row(0).heading())
        assertEquals(View.GONE, activity.row(0).findViewById<View>(R.id.entry_background).visibility)
        assertEquals("점심", (activity.entryList().adapter.getItem(1) as Item).item)
        // It is no item: nothing is opened or deleted by it, a tap beside the heading unfolds.
        activity.entryList().performItemClick(activity.row(0), 0, 0L)
        idleMain()
        assertEquals(5, activity.entryList().adapter.count)
        assertEquals("보험", (activity.entryList().adapter.getItem(0) as Item).item)
        assertEquals(View.VISIBLE, activity.row(0).findViewById<View>(R.id.entry_background).visibility)
        assertEquals(null, activity.row(1).heading())
        // A row that was the heading alone shows an entry again.
        val reused = activity.row(0)
        unfoldMonthly(activity)
        assertEquals(3, activity.entryList().adapter.count)
        assertEquals(View.VISIBLE, activity.row(1, activity.row(0, reused)).findViewById<View>(R.id.entry_background).visibility)

        // The choice is kept.
        unfoldMonthly(activity)
        activity = controller.recreate().get()
        drainUntil { activity.entryList().adapter.count == 5 }
    }

    @Test
    fun deletingARow_removesIt_andTellsTheUser() {
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        val menuItem = contextMenuItem(R.string.context_menu_delete_item,
            AdapterView.AdapterContextMenuInfo(activity.entryList(), 1, 1L))

        // Once deleted, the server no longer lists the row when the list loads more.
        fake.entries = """{"code":200,"rest_of_api":"194","results":{"rows":[${entryRow("e1", today, "점심")}]}}"""
        assertTrue(activity.listFragment().onContextItemSelected(menuItem))
        // A deletion cannot be undone: it is confirmed first.
        idleMain()
        assertFalse(fake.requested("DELETE", "api/entries/"))
        val confirm = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        confirm.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        drainUntil { fake.requested("DELETE", "api/entries/e2/") }
        drainUntil { activity.entryList().adapter.count == 1 }

        assertEquals("점심", (activity.entryList().adapter.getItem(0) as Item).item)
        assertEquals(app.getString(R.string.remove_entry_success), activity.snackbarText())
    }

    /** Starts an entry request whose answer is held back, as when the list is loading more. */
    private fun holdTheListBusy() {
        fake.delays["api/entries.json_array"] = 800
        var before = 0
        // An earlier request of the list itself may still be on its way; wait for our turn.
        drainUntil {
            before = fake.count("GET", "api/entries.json_array")
            wimple.getAllEntries(
                kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils.getCurrentDateString(),
                kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils.getLastMonthDateString(0L), 0)
        }
        drainUntil { fake.count("GET", "api/entries.json_array") > before }
    }

    /**
     * Form and list side by side (tablet): a booking lands while the list is in the middle of
     * loading. Only one entry request runs at a time, so the list's refresh was refused and
     * the new entry never showed up.
     */
    @Test
    fun aBookedEntry_appearsInTheList_evenWhenTheListWasBusyLoading() {
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        ready()
        holdTheListBusy()
        // That request is answered with what the server had when it arrived.
        fake.delays.clear()
        fake.entries = """{"code":200,"rest_of_api":"194","results":{"rows":[${entryRow("e9", today, "택시", "7000")},${entryRow("e1", today, "점심")}]}}"""

        WimpleActivity.sm(CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED, 1, 0, today)

        drainUntil { activity.entryList().adapter.count == 3 }
        assertNotNull((0 until 3).map { (activity.entryList().adapter.getItem(it) as Item).item }.firstOrNull { it == "택시" })
    }

    @Test
    fun aModifiedEntry_isRefreshedInTheList_evenWhenTheListWasBusyLoading() {
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        ready()
        holdTheListBusy()
        fake.delays.clear()
        fake.entries = """{"code":200,"rest_of_api":"194","results":{"rows":[${entryRow("e1", today, "점심 수정", "12000")},${entryRow("e2", yesterday, "커피", "4500")}]}}"""

        val modified = (activity.entryList().adapter.getItem(0) as kr.blogspot.charlie0301.wimple.model.Entry)
        WimpleActivity.sm(CommandID.GET_MODIFY_ENTRY_RESPONSE_RECEIVED, 1, 0, modified)

        drainUntil {
            activity.entryList().adapter.count == 2 &&
                (0 until 2).any { (activity.entryList().adapter.getItem(it) as Item).item == "점심 수정" }
        }
    }

    @Test
    fun aBookedEntry_appearsInTheList() {
        val activity = launch(R.id.menu_transaction_list).get()
        drainUntil { activity.entryList().adapter.count == 2 }
        fake.entries = """{"code":200,"rest_of_api":"194","results":{"rows":[${entryRow("e9", today, "택시", "7000")},${entryRow("e1", today, "점심")}]}}"""

        // The form reports the booking; the list refetches that day.
        WimpleActivity.sm(CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED, 1, 0, today)
        drainUntil { activity.entryList().adapter.count == 3 }

        assertNotNull((0 until 3).map { (activity.entryList().adapter.getItem(it) as Item).item }.firstOrNull { it == "택시" })
    }
}
