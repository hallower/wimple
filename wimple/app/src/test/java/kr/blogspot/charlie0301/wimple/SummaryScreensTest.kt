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

    private val bs = "api/bs.json_array"

    private fun bsAnswer(vararg assets: Pair<String, Int>) = """{"code":200,"rest_of_api":"150","results":{
        "assets":{"total":${assets.sumOf { it.second }},"accounts":[${assets.joinToString(",") { """{"account_id":"${it.first}","money":${it.second}}""" }}]},
        "liabilities":{"total":0,"accounts":[]}}}"""

    /** The savings screen shows the server's rows; an account the answer no longer has goes. */
    @Test
    fun theSavingScreen_dropsARowTheNewAnswerNoLongerHas() {
        fake.custom[bs] = bsAnswer("x1" to 500_000)
        val first = launch(R.id.menu_saving)
        drainUntil { first.get().incomeList().adapter.count == 1 }
        close(first)
        fake.custom[bs] = bsAnswer()
        val askedBefore = fake.count("GET", bs)

        val activity = launch(R.id.menu_saving).get()
        drainUntil { fake.count("GET", bs) > askedBefore }
        AppFlowTestSupport.settle(800)

        assertEquals(0, activity.incomeList().adapter.count)
    }

    /**
     * The main screen made again (fold, dark mode, language): the saving screen asks for its
     * figures as its view is made, before the screen resumes. That answer went to the
     * destroyed screen, and the saving screen, waiting for it, never asked for its refresh.
     */
    @Test
    fun aRecreatedScreen_hearsTheAnswerThatCameBeforeItResumed() {
        fake.custom[bs] = bsAnswer("x1" to 500_000)
        val first = launch(R.id.menu_saving)
        drainUntil { first.get().incomeList().adapter.count == 1 }
        close(first)
        val askedBefore = fake.count("GET", bs)

        val again = Robolectric.buildActivity(
            WimpleActivity::class.java,
            Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_saving)
        ).create().start()
        // Not resumed yet: the cached answer arrives meanwhile.
        drainUntil { again.get().incomeList().adapter.count == 1 }
        drainUntil { fake.count("GET", bs) > askedBefore }
        again.resume()
    }

    private fun WimpleActivity.columnTitles() = findViewById<ViewGroup>(R.id.column_titles)

    private fun shownTexts(row: ViewGroup): List<String> =
        listOf(R.id.as_item_title, R.id.as_item_amount, R.id.as_item_percentage, R.id.as_item_budget)
            .map { row.findViewById<TextView>(it) }.filter { it.visibility == android.view.View.VISIBLE }
            .map { it.text.toString() }

    /** Four columns of figures had no titles; they stand right over their columns. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "ko")
    fun theTables_nameTheirColumns() {
        val expense = launch(R.id.menu_expense).get()
        drainUntil { expense.expenseList().adapter.count == 3 && shownTexts(expense.columnTitles()).size == 4 }
        assertEquals(android.view.View.VISIBLE, expense.columnTitles().visibility)
        assertEquals(listOf("항목", "금액", "사용률", "예산"), shownTexts(expense.columnTitles()))

        val list = expense.expenseList()
        val account = (0 until list.adapter.count).first { !(list.adapter.getItem(it) as AccountState).group }
        val row = list.adapter.getView(account, null, list) as ViewGroup
        val width = android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
        for (r in listOf(row, expense.columnTitles())) {
            r.measure(width, android.view.View.MeasureSpec.UNSPECIFIED)
            r.layout(0, 0, r.measuredWidth, r.measuredHeight)
        }
        for (id in listOf(R.id.as_item_amount, R.id.as_item_percentage, R.id.as_item_budget)) {
            assertEquals(row.findViewById<TextView>(id).right, expense.columnTitles().findViewById<TextView>(id).right)
        }

        val income = launch(R.id.menu_income).get()
        drainUntil { income.incomeList().adapter.count == 1 && shownTexts(income.columnTitles()).size == 4 }
        assertEquals(listOf("항목", "금액", "달성률", "예산"), shownTexts(income.columnTitles()))
    }

    /** Without a budget the two columns about it showed dashes only. */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "ko")
    fun aTableWithoutBudgets_leavesTheirColumnsOut() {
        fake.custom[expenseBudget] = """{"code":200,"rest_of_api":"150","results":{"aggregate":{
            "total":{"budget":0,"money":150000,"remains":0},
            "accounts":[{"account_id":"x41","budget":0,"money":100000,"remains":0}]}}}"""
        val activity = launch(R.id.menu_expense).get()
        drainUntil { activity.expenseList().adapter.count == 3 && fake.requested("GET", expenseBudget) }
        AppFlowTestSupport.settle(300)

        assertEquals(listOf("항목", "금액"), shownTexts(activity.columnTitles()))
        val list = activity.expenseList()
        assertEquals(2, shownTexts(list.adapter.getView(0, null, list) as ViewGroup).size)
    }

    /** A row without a budget, drawn into a view a budgeted row used, shows no budget. */
    @Test
    fun aRowWithoutABudget_doesNotShowTheBudgetOfTheRowBeforeIt() {
        val activity = launch(R.id.menu_expense).get()
        val list = activity.expenseList()
        drainUntil { list.adapter.count == 3 && budgetShown(list, "식비") == "200,000" }
        val position = { name: String -> (0 until list.adapter.count).first { (list.adapter.getItem(it) as AccountState).accountName == name } }

        val used = list.adapter.getView(position("식비"), null, list)
        val reused = list.adapter.getView(position("교통"), used, list) as ViewGroup

        assertEquals("", reused.findViewById<TextView>(R.id.as_item_budget).text.toString())
    }

    /**
     * The cache holds one month. Opened in a new month without a connection, the screen
     * showed last month's income as this month's.
     */
    @Test
    fun theIncomeScreen_doesNotShowAnotherMonthsCacheAsThisMonths() {
        val first = launch(R.id.menu_income)
        drainUntil { first.get().incomeList().adapter.count == 1 }
        close(first)
        // The cache was written for another month; now the server cannot be reached.
        app.getSharedPreferences("wimple.summary.cache", Context.MODE_PRIVATE).edit()
            .putString("income_expense", "20000101").apply()
        fake.failing += pl
        val askedBefore = fake.count("GET", pl)

        val activity = launch(R.id.menu_income).get()
        drainUntil { fake.count("GET", pl) > askedBefore }
        AppFlowTestSupport.settle(800)

        assertEquals(0, activity.incomeList().adapter.count)
    }

    /**
     * The screens ask for a refresh on the cached answer, while the thread that read it may
     * not have let go yet. That refresh used to be dropped without a word.
     */
    @Test
    fun aRefreshAskedWhileTheCacheIsRead_stillReachesTheServer() {
        val first = launch(R.id.menu_saving)
        drainUntil { first.get().incomeList().adapter.count >= 0 && fake.count("GET", bs) >= 1 }
        close(first)
        AppFlowTestSupport.settle(300)
        repeat(5) {
            val bsBefore = fake.count("GET", bs)
            val plBefore = fake.count("GET", pl)
            wimple.getFinancialState("", false)
            wimple.getFinancialState("", true)
            wimple.getIncomeAndExpense("20261201", "20261231", false)
            wimple.getIncomeAndExpense("20261201", "20261231", true)
            drainUntil { fake.count("GET", bs) > bsBefore && fake.count("GET", pl) > plBefore }
            AppFlowTestSupport.settle(200)
        }
    }

    @Test
    fun theOverviewBars_scaleToTheLarger_andAreEmptyWithNothingToCompare() {
        assertEquals(1000 to 500, IncomeExpenseSummaryFragment.barWidths(1000, 200.0, 100.0))
        assertEquals(250 to 1000, IncomeExpenseSummaryFragment.barWidths(1000, 100.0, 400.0))
        assertEquals("nothing yet this month", 0 to 0, IncomeExpenseSummaryFragment.barWidths(1000, 0.0, 0.0))
        assertEquals("only refunds so far", 0 to 0, IncomeExpenseSummaryFragment.barWidths(1000, 0.0, -500.0))
        assertEquals(1000 to 0, IncomeExpenseSummaryFragment.barWidths(1000, 300.0, -500.0))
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

        assertEquals("last month's amount is gone", 0.0, rows(activity.incomeList()).getValue("급여").amount, 0.0)
        assertEquals("no pie of last month's income either", 0, activity.findViewById<ViewGroup>(R.id.chart).childCount)
    }

    /** Before payday the income screen was a blank page; the expense screen lists its zeros. */
    @Test
    fun aMonthWithoutIncomeYet_listsTheIncomeAccountsAtZero() {
        fake.custom[pl] = plAnswer(income = 0, food = 100_000, transport = 50_000)
        val activity = launch(R.id.menu_income).get()
        drainUntil { fake.count("GET", pl) >= 2 }
        AppFlowTestSupport.settle(400)

        assertEquals(setOf("급여"), rows(activity.incomeList()).keys)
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
        assertFalse("the chart library's sample text", pie.description.isEnabled)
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

    /** Closed with Back, the notice came straight back with the next request. */
    @Test
    fun theQuotaNotice_closedWithBack_staysAwayToo() {
        val notice = Robolectric.buildActivity(PaymentNoticeActivity::class.java).setup().get()

        @Suppress("DEPRECATION")
        notice.onBackPressed()

        assertTrue(notice.isFinishing)
        assertTrue(PaymentNoticeActivity.isSnoozed(app))
    }

    /** The quota figure in the drawer was the previous user's after a logout. */
    @Test
    fun loggingOut_forgetsTheQuotaFigure() {
        wimple.setRemainedAPICall("150")

        wimple.cleanAuth()

        assertEquals(-1, wimple.remainedAPICall)
    }
}
