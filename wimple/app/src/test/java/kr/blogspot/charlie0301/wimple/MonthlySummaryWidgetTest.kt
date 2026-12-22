package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Intent
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.settle
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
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

/**
 * The home-screen month widget: what it stores and shows when the app has no screen open,
 * when a refresh fails, and when the account or the ledger changes.
 */
@RunWith(RobolectricTestRunner::class)
class MonthlySummaryWidgetTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private lateinit var mgr: AppWidgetManager
    private val wimple = WimpleImpl.getInstance()
    private val entries = "api/entries.json_array"
    private var widgetId = 0

    /** Expense of the month by ledger; the widget must show the current ledger's. */
    private val expenseOf = java.util.concurrent.ConcurrentHashMap(mapOf("s1" to 15_000L, "s7" to 99_000L))

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        mgr = AppWidgetManager.getInstance(app)
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        fake.responder = { method, path -> if (method == "GET" && path.startsWith(entries)) monthAnswer(path) else null }
    }

    @After
    fun tearDown() {
        fake.close()
        wimple.resetForTest()
    }

    private fun row(id: Int, date: String, left: String, leftId: String, right: String, rightId: String, money: Long) =
        """{"entry_id":"$id","l_account":"$left","l_account_id":"$leftId","r_account":"$right","r_account_id":"$rightId",
        "item":"내역","money":"$money","memo":"","app_id":"140","entry_date":"$date","total":"0"}""".trimIndent()

    private fun answer(rows: List<String>) =
        """{"code":200,"rest_of_api":"194","results":{"rows":[${rows.joinToString(",")}]}}"""

    /** One income and two expenses in the month asked for; a second page has nothing more. */
    private fun monthAnswer(path: String): String {
        if (path.contains("max=")) return answer(emptyList())
        val month = Regex("start_date=(\\d{6})").find(path)!!.groupValues[1]
        val section = Regex("section_id=([^&]*)").find(path)!!.groupValues[1]
        val expense = expenseOf[section] ?: 0L
        return answer(listOf(
            row(3, "${month}05.0001", "assets", "x1", "income", "x21", 300_000),
            row(2, "${month}03.0002", "expenses", "x41", "assets", "x1", expense - 5_000),
            row(1, "${month}03.0001", "expenses", "x41", "assets", "x1", 5_000)
        ))
    }

    /** The app has been opened: the session is loaded, as on most days. */
    private fun openTheAppOnce() {
        val warm = Robolectric.buildActivity(WimpleActivity::class.java).setup()
        drainUntil { wimple.isInitializedFinished }
        warm.pause().stop().destroy()
        idleMain()
    }

    private fun placeWidget() {
        widgetId = shadowOf(mgr).createWidget(MonthlySummaryWidgetProvider::class.java, R.layout.widget_monthly_summary)
    }

    /** Places the widget and waits until its first fetch is over, not just stored. */
    private fun placeWidgetAndLoad() {
        placeWidget()
        drainUntil { cache() != null }
        settle(400)
    }

    private fun cache(): MonthlySummaryWidgetProvider.Companion.MonthlyCacheData? {
        val (year, month) = MonthlySummaryWidgetProvider.computeYearMonth(app, widgetId)
        return MonthlySummaryWidgetProvider.readCache(app, widgetId, year, month)
    }

    private fun tap(action: String) {
        MonthlySummaryWidgetProvider().onReceive(
            app,
            Intent(app, MonthlySummaryWidgetProvider::class.java).setAction(action)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        )
    }

    private fun entryRequests() = fake.count("GET", entries)

    @Test
    fun aWidgetPlacedWhileSignedIn_loadsTheMonth() {
        openTheAppOnce()

        placeWidget()
        drainUntil { cache() != null }

        assertEquals(15_000L, cache()!!.totalExpense)
        assertEquals(300_000L, cache()!!.totalIncome)
        assertEquals(15_000L, cache()!!.perDay[3]!![1])
    }

    /**
     * After a reboot, or once Android has ended the app, the widget runs with no screen
     * having loaded the session. It then told a signed-in user to sign in, and a refresh
     * threw away the month it had shown.
     */
    @Test
    fun inAProcessWhereNoScreenHasRun_theWidgetStillLoadsTheMonth() {
        wimple.resetForTest()

        placeWidget()
        drainUntil { cache()?.totalExpense == 15_000L }

        assertEquals(300_000L, cache()!!.totalIncome)
    }

    /** A refresh without network or quota used to replace the month with zeros. */
    @Test
    fun aRefreshThatFails_keepsTheMonthItHad() {
        openTheAppOnce()
        placeWidgetAndLoad()
        fake.failing += entries

        tap(MonthlySummaryWidgetProvider.ACTION_REFRESH)
        drainUntil { entryRequests() >= 3 }
        settle(600)

        assertNotNull(cache())
        assertEquals(15_000L, cache()!!.totalExpense)
        assertEquals(300_000L, cache()!!.totalIncome)
    }

    @Test
    fun aRefreshThatSucceeds_replacesTheMonth() {
        openTheAppOnce()
        placeWidgetAndLoad()
        expenseOf["s1"] = 42_000L

        tap(MonthlySummaryWidgetProvider.ACTION_REFRESH)
        drainUntil { cache()?.totalExpense == 42_000L }
    }

    /** A fetch cut short on a later page used to be stored as if it were the whole month. */
    @Test
    fun aFetchCutShort_isNotStoredAsAMonth() {
        openTheAppOnce()
        fake.responder = { method, path ->
            when {
                method != "GET" || !path.startsWith(entries) -> null
                path.contains("max=") -> """{"code":402,"message":"quota"}"""
                else -> monthAnswer(path)
            }
        }

        placeWidget()
        drainUntil { entryRequests() >= 2 }
        settle(600)

        assertNull("half a month is not a month", cache())
    }

    /** The widget kept the previous account's figures on the home screen after a logout. */
    @Test
    fun loggingOut_takesTheFiguresOffTheWidget() {
        openTheAppOnce()
        placeWidget()
        drainUntil { cache() != null }

        SessionActions.logout(app)
        settle(600)

        assertNull(cache())
    }

    @Test
    fun switchingTheLedger_replacesTheFiguresWithTheNewLedgers() {
        openTheAppOnce()
        placeWidget()
        drainUntil { cache()?.totalExpense == 15_000L }

        SessionActions.switchSection(app, "s7", "우리집")
        drainUntil { cache()?.totalExpense == 99_000L }
    }

    /** A ledger switch while a fetch is running: the new ledger's month is still loaded. */
    @Test
    fun aLedgerSwitchDuringAFetch_stillLoadsTheNewLedger() {
        openTheAppOnce()
        fake.delays[entries] = 1_500L
        placeWidget()
        drainUntil { entryRequests() >= 1 }

        SessionActions.switchSection(app, "s7", "우리집")
        fake.delays.clear()

        drainUntil(10_000) { cache()?.totalExpense == 99_000L }
    }

    /** An entry booked in the app: the month on show is fetched again at the next update. */
    @Test
    fun aBookingInTheApp_isOnTheWidgetAfterTheNextUpdate() {
        openTheAppOnce()
        placeWidgetAndLoad()
        val before = entryRequests()

        MonthlySummaryWidgetProvider().onUpdate(app, mgr, intArrayOf(widgetId))
        settle(600)
        assertEquals("nothing changed: the stored month is shown", before, entryRequests())

        expenseOf["s1"] = 20_000L
        MonthlySummaryWidgetProvider.onEntriesChanged(app)
        MonthlySummaryWidgetProvider().onUpdate(app, mgr, intArrayOf(widgetId))
        drainUntil { cache()?.totalExpense == 20_000L }
    }

    /**
     * Seen on the phone: an entry booked in the app was not on the widget until its next
     * hourly update. It is fetched a moment after the booking, once for several in a row.
     */
    @Test
    fun aBookingInTheApp_isOnTheWidgetAMomentLater_withoutWaitingForAnUpdate() {
        openTheAppOnce()
        placeWidgetAndLoad()
        val before = entryRequests()

        expenseOf["s1"] = 20_000L
        repeat(3) { MonthlySummaryWidgetProvider.onEntriesChanged(app) }
        settle(300)
        assertEquals("not at once: more bookings may follow", before, entryRequests())

        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(4))
        drainUntil { cache()?.totalExpense == 20_000L }
        settle(400)
        assertEquals("one fetch (two pages) for the three bookings", before + 2, entryRequests())
    }

    /** Any app can send an update for any widget id; only our own widgets are served. */
    @Test
    fun anUpdateForAWidgetThatIsNotOurs_asksTheServerNothing() {
        openTheAppOnce()
        val before = entryRequests()

        MonthlySummaryWidgetProvider().onUpdate(app, mgr, intArrayOf(9_999))
        settle(600)

        assertEquals(before, entryRequests())
    }

    // --- what was seen on a Galaxy S20+: a 4x4 widget reported as 348 x 494 dp ---

    /** Height of one row as the phone drew it: 83dp with a 13.9sp amount and a 19.5sp day. */
    private fun drawnRowDp(s: MonthlySummaryWidgetProvider.Companion.WidgetSizes) = (s.day + 3 * s.amount) * 1.263f + 6f

    /**
     * December 2026 has five weeks. The rows were 83dp high in a grid of 367dp, so the
     * week of the 27th was cut off below its day numbers.
     */
    @Test
    fun theLastWeekOfTheMonth_fitsIntoTheWidget() {
        assertEquals(5, MonthlySummaryWidgetProvider.rowsOf(2026, 12))
        val s = MonthlySummaryWidgetProvider.sizesFor(348f, 494f, 5, 1f)
        assertTrue("five rows of ${drawnRowDp(s)}dp", 5 * drawnRowDp(s) + 4 <= 367f)
        assertTrue("still readable: ${s.amount}", s.amount >= 10f)
    }

    /**
     * Made one cell higher (reported as 621dp, drawn 582dp: a grid of 484dp), the rows kept
     * their height and a third of the widget stayed empty below them.
     */
    @Test
    fun aHigherWidget_spreadsItsRowsOverTheHeight() {
        val s = MonthlySummaryWidgetProvider.sizesFor(348f, 621f, 5, 1f)
        val rows = 5 * (drawnRowDp(s) + 2 * s.rowPadDp) + 4
        assertTrue("fits: $rows", rows <= 484f)
        assertTrue("fills: $rows", rows >= 484f * 0.85f)
        assertEquals("nothing to spread in the 4x4 widget", 0f,
            MonthlySummaryWidgetProvider.sizesFor(348f, 494f, 5, 1f).rowPadDp, 0.5f)
    }

    @Test
    fun aLargerSystemFont_stillFits() {
        val s = MonthlySummaryWidgetProvider.sizesFor(348f, 494f, 5, 1.3f)
        val row = (s.day + 3 * s.amount) * 1.3f * 1.263f + 6f
        assertTrue("five rows of ${row}dp", 5 * row + 4 <= 367f)
    }

    @Test
    fun aMonth_takesTheWeeksItNeeds() {
        assertEquals(4, MonthlySummaryWidgetProvider.rowsOf(2026, 2))   // 28 days from a Sunday
        assertEquals(6, MonthlySummaryWidgetProvider.rowsOf(2026, 8))   // 31 days from a Saturday
    }

    /** "+150만" and "+385만" were cut to "+150…": the Korean unit is twice as wide as a digit. */
    @Test
    fun anAmount_isNeverCutShort() {
        val s = MonthlySummaryWidgetProvider.sizesFor(348f, 494f, 5, 1f)
        val cell = (348f - 18f) / 7f
        fun widthDp(text: String, sp: Float) = MonthlySummaryWidgetProvider.textEm(text) * sp
        for (text in listOf("+150만", "+385만", "-1234만", "+9999만", "-0.5만")) {
            val sp = MonthlySummaryWidgetProvider.fitAmountSize(text, s.amount, cell, 1f)
            assertTrue("$text at ${sp}sp", widthDp(text, sp) <= cell - 6f)
        }
        assertEquals("a short amount keeps the common size",
            s.amount, MonthlySummaryWidgetProvider.fitAmountSize("-4만", s.amount, cell, 1f), 0f)
        // Measured on the phone: "+150만" needs 3.2 times its text size.
        assertTrue(MonthlySummaryWidgetProvider.textEm("+150만") >= 3.2f)
    }

    /** The arrows and the refresh icon were white on the light widget. */
    @Test
    fun theIcons_takeTheColourOfTheText() {
        val root = android.view.LayoutInflater.from(app).inflate(R.layout.widget_monthly_summary, null)
        val label = root.findViewById<android.widget.TextView>(R.id.widget_month_label)
        for (id in listOf(R.id.widget_btn_prev, R.id.widget_btn_next, R.id.widget_btn_refresh)) {
            val tint = root.findViewById<android.widget.ImageView>(id).imageTintList
            assertNotNull(tint)
            assertEquals(label.currentTextColor, tint!!.defaultColor)
        }
    }

    /**
     * The grid always had six rows; the cells without a day were lower than the others,
     * which left a grey bar under them.
     */
    @Test
    fun theGrid_hasTheWeeksOfTheMonth_andCellsOfOneHeight() {
        openTheAppOnce()
        placeWidgetAndLoad()
        val (year, month) = MonthlySummaryWidgetProvider.computeYearMonth(app, widgetId)
        val service = Robolectric.setupService(MonthlySummaryWidgetService::class.java)
        val factory = service.onGetViewFactory(
            Intent(app, MonthlySummaryWidgetService::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        factory.onDataSetChanged()

        assertEquals(MonthlySummaryWidgetProvider.rowsOf(year, month) * 7, factory.count)
        fun daySize(position: Int): Float {
            val cell = factory.getViewAt(position).apply(app, android.widget.FrameLayout(app))
            return cell.findViewById<android.widget.TextView>(R.id.widget_cell_day).textSize
        }
        val sizes = (0 until factory.count).map { daySize(it) }.toSet()
        assertEquals("every cell, with a day or without: $sizes", 1, sizes.size)
    }

    /** A day whose refunds exceed its spending used to read "--5만", a reversed income "+-5만". */
    @Test
    fun amounts_carryOneSign() {
        assertEquals("+5만", MonthlySummaryWidgetProvider.signedCompact(50_000L))
        assertEquals("-5만", MonthlySummaryWidgetProvider.signedCompact(-50_000L))
        assertEquals("0", MonthlySummaryWidgetProvider.signedCompact(0L))
        assertFalse(MonthlySummaryWidgetProvider.signedCompact(-50_000L).contains("+"))
    }
}
