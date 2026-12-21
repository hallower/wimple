package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.github.mikephil.charting.charts.PieChart
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.model.AccountState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController

/**
 * The income and expense summary screens: what they show from the server's answers and
 * from the local cache, and the notice shown when the daily request quota is used up.
 */
@RunWith(RobolectricTestRunner::class)
class SummaryScreensTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val pl = "api/pl.json_array"
    private val expenseBudget = "api/budget/expenses.json_array"
    private val incomeBudget = "api/budget/income.json_array"

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        fake.accounts = """{"code":200,"rest_of_api":"196","results":{
            "assets":[{"account_id":"x1","type":"account","title":"현금","memo":"","open_date":"20200101","close_date":"29991231","category":""}],
            "income":[{"account_id":"x21","type":"account","title":"급여","memo":"","open_date":"20200101","close_date":"29991231","category":""}],
            "expenses":[
              {"account_id":"x40","type":"group","title":"생활비","memo":"","open_date":"20200101","close_date":"29991231","category":""},
              {"account_id":"x41","type":"account","title":"식비","memo":"","open_date":"20200101","close_date":"29991231","category":""},
              {"account_id":"x42","type":"account","title":"교통","memo":"","open_date":"20200101","close_date":"29991231","category":""}]}}"""
        fake.custom[pl] = plAnswer(income = 3_000_000, food = 100_000, transport = 50_000)
        fake.custom[expenseBudget] = """{"code":200,"rest_of_api":"149","results":{"aggregate":{
            "total":{"budget":500000,"money":150000,"remains":350000},
            "accounts":[{"account_id":"x41","budget":200000,"money":100000,"remains":100000}]}}}"""
        fake.custom[incomeBudget] = """{"code":200,"rest_of_api":"148","results":{"aggregate":{
            "total":{"budget":2500000,"money":3000000,"remains":-500000},
            "accounts":[{"account_id":"x21","budget":2500000,"money":3000000,"remains":-500000}]}}}"""
        // The app opens on the entry form, which loads the accounts the summaries name
        // their rows with.
        val warm = launch(R.id.menu_transaction_insert)
        drainUntil { wimple.isInitializedFinished && wimple.accountIdMap.containsKey("x42") }
        close(warm)
    }

    @After
    fun tearDown() {
        fake.close()
        wimple.resetForTest()
    }

    private fun plAnswer(income: Int, food: Int, transport: Int) = """{"code":200,"rest_of_api":"150","results":{
        "income":{"total":$income,"accounts":[{"account_id":"x21","money":$income}]},
        "expenses":{"total":${food + transport},"accounts":[
            {"account_id":"x40","money":${food + transport}},
            {"account_id":"x41","money":$food},
            {"account_id":"x42","money":$transport}]}}}"""

    private fun launch(menuId: Int): ActivityController<WimpleActivity> =
        Robolectric.buildActivity(
            WimpleActivity::class.java,
            Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, menuId)
        ).setup()

    private fun rows(list: ListView): Map<String, AccountState> =
        (0 until list.adapter.count).map { list.adapter.getItem(it) as AccountState }.associateBy { it.accountName }

    /** The budget column of the row of [accountName], as drawn. */
    private fun budgetShown(list: ListView, accountName: String): String {
        val position = (0 until list.adapter.count).first { (list.adapter.getItem(it) as AccountState).accountName == accountName }
        val row = list.adapter.getView(position, null, list) as ViewGroup
        return row.findViewById<TextView>(R.id.as_item_budget).text.toString()
    }

    private fun WimpleActivity.expenseList() = findViewById<ListView>(R.id.debt_list_view)
    private fun WimpleActivity.incomeList() = findViewById<ListView>(R.id.saving_list_view)

    private fun close(controller: ActivityController<WimpleActivity>) {
        controller.pause().stop().destroy()
        idleMain()
    }

    /** A month without spending shows 0 spent; -1 * 0.0 used to print "-0". */
    @Test
    fun aMonthWithoutSpending_showsZero_notMinusZero() {
        fake.custom[pl] = plAnswer(income = 3_000_000, food = 0, transport = 0)
        val activity = launch(R.id.menu_income_expense_overview).get()
        val shown = { id: Int -> activity.findViewById<TextView>(id)?.text?.toString() }
        drainUntil { shown(R.id.ine_income_value) == "3,000,000" }

        assertEquals("0", shown(R.id.ine_expense_value))
    }

    @Test
    fun theExpenseScreen_showsAmountsAndBudgets() {
        val activity = launch(R.id.menu_expense).get()
        drainUntil { activity.expenseList().adapter.count == 3 && budgetShown(activity.expenseList(), "식비") == "200,000" }

        assertEquals(100_000.0, rows(activity.expenseList())["식비"]!!.amount, 0.0)
        assertEquals(50_000.0, rows(activity.expenseList())["교통"]!!.amount, 0.0)
    }

    /**
     * The budgets were stored but could not be read back: the cached answer was an empty
     * one, taken for a real one. Offline, or once the quota was used up, the budget column
     * stayed empty.
     */
    @Test
    fun theExpenseScreen_showsTheBudgetFromTheCache_whenTheServerCannotBeAsked() {
        val first = launch(R.id.menu_expense)
        drainUntil { first.get().expenseList().adapter.count == 3 && budgetShown(first.get().expenseList(), "식비") == "200,000" }
        close(first)
        fake.custom.remove(expenseBudget)
        fake.custom.remove(incomeBudget)
        fake.failing += "api/budget"

        val activity = launch(R.id.menu_expense).get()
        drainUntil { activity.expenseList().adapter.count == 3 }
        AppFlowTestSupport.settle(600)

        assertEquals("200,000", budgetShown(activity.expenseList(), "식비"))
    }

    /** The income budget and the expense budget are kept apart, the totals included. */
    @Test
    fun theIncomeScreen_showsTheIncomeBudgetFromTheCache() {
        val first = launch(R.id.menu_income)
        drainUntil { first.get().incomeList().adapter.count == 1 && budgetShown(first.get().incomeList(), "급여") == "2,500,000" }
        close(first)
        fake.failing += "api/budget"

        val activity = launch(R.id.menu_income).get()
        drainUntil { activity.incomeList().adapter.count == 1 }
        AppFlowTestSupport.settle(600)

        assertEquals("2,500,000", budgetShown(activity.incomeList(), "급여"))
    }

    /**
     * The screen first shows the cached figures, then the server's. A row the new answer
     * no longer has (a new month without income yet) used to stay with last month's amount.
     */
    @Test
    fun theIncomeScreen_dropsARowTheNewAnswerNoLongerHas() {
        val first = launch(R.id.menu_income)
        drainUntil { first.get().incomeList().adapter.count == 1 }
        close(first)
        fake.custom[pl] = plAnswer(income = 0, food = 100_000, transport = 50_000)
        val askedBefore = fake.count("GET", pl)

        val activity = launch(R.id.menu_income).get()
        // The cached answer is shown first; then the server is asked and its answer drawn.
        drainUntil { fake.count("GET", pl) > askedBefore }
        AppFlowTestSupport.settle(800)

        assertEquals(0, activity.incomeList().adapter.count)
        assertEquals("no pie of last month's income either", 0, activity.findViewById<ViewGroup>(R.id.chart).childCount)
    }

    /** Groups and their members were both drawn in the expense pie, halving every share. */
    @Test
    fun theExpensePie_countsAccountsOrGroups_notBoth() {
        val activity = launch(R.id.menu_expense).get()
        drainUntil { activity.expenseList().adapter.count == 3 && activity.findViewById<ViewGroup>(R.id.chart).childCount > 0 }
        drainUntil { fake.count("GET", pl) >= 2 }
        AppFlowTestSupport.settle(400)

        val pie = activity.findViewById<ViewGroup>(R.id.chart).getChildAt(0) as PieChart
        val labels = (0 until pie.data.dataSet.entryCount).map { pie.data.dataSet.getEntryForIndex(it).label }

        assertEquals(listOf("식비", "교통"), labels)
    }

    // ----- the quota notice -----

    private fun closedAt(millisAgo: Long) {
        app.getSharedPreferences("wimple.settings", Context.MODE_PRIVATE).edit()
            .putLong("nomoretime", System.currentTimeMillis() - millisAgo).apply()
    }

    private val hour = 60L * 60 * 1000

    @Test
    fun theQuotaNotice_staysAwayForTwelveHoursAfterClose() {
        closedAt(2 * hour)

        assertTrue(Robolectric.buildActivity(PaymentNoticeActivity::class.java).setup().get().isFinishing)
        assertTrue(PaymentNoticeActivity.isSnoozed(app))
    }

    /** One "close" used to silence the notice for good: every later quota day went unexplained. */
    @Test
    fun theQuotaNotice_comesBackAfterTwelveHours() {
        closedAt(13 * hour)

        assertFalse(PaymentNoticeActivity.isSnoozed(app))
        assertFalse(Robolectric.buildActivity(PaymentNoticeActivity::class.java).setup().get().isFinishing)
    }

    @Test
    fun theQuotaNotice_neverClosed_isShown() {
        assertFalse(PaymentNoticeActivity.isSnoozed(app))
        assertFalse(Robolectric.buildActivity(PaymentNoticeActivity::class.java).setup().get().isFinishing)
    }
}
