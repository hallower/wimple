package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.Source
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Review fixes A3/A4: a monthly-item match on amount and due day alone is a suggestion, not
 * an auto-confirm; and AI similarity never substitutes an arbitrary income account when the
 * best-matching entry is not an income entry.
 */
@RunWith(RobolectricTestRunner::class)
class MonthlyAndSimilarityGuardTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private val bank = Account("assets", "x4", "account", "새마을금고1234", "", "", "", "")
    private val card = Account("liabilities", "x34", "account", "하나카드_하나1*2*", "", "", "", "")
    private val housing = Account("expenses", "x59", "account", "주거비", "", "", "", "")
    private val goods = Account("expenses", "x48", "account", "잡화", "", "", "", "")
    private val otherIncome = Account("income", "x60", "account", "기타수입", "", "", "", "")
    private val salary = Account("income", "x61", "account", "급여", "", "", "", "")
    private val accounts = listOf(bank, card, housing, goods, otherIncome, salary)

    private var entries: List<Entry> = emptyList()
    private var monthly: List<Item> = emptyList()
    private var extractAnswer: String? = null
    private var similarityAnswer: String? = null

    // 2026-12-21 09:00 KST
    private val notiTime = 1_797_819_600_000L

    @Before
    fun setUp() {
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = accounts
            override fun entries() = entries
            override fun monthlyItems() = monthly
        }
        BankNotificationClassifier.modelGateway = { prompt ->
            if (prompt.startsWith("한국어 은행 알림에서")) extractAnswer else similarityAnswer
        }
        BankNotificationClassifier.clock = { notiTime + 60_000L }
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putString("pref_genaiCachedStatus", GenAiAvailability.Status.AVAILABLE.name).apply()
        MerchantMappingDBHandler(ctx).clear()
        ExtractionExampleDBHandler(ctx).clear()
        AiClassificationLog.clear(ctx)
        LocalReviewQueue.clear(ctx)
    }

    @After
    fun tearDown() {
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().clear().apply()
    }

    private fun classify(pkg: String, label: String, title: String, text: String): BankNotificationClassifier.Result {
        LocalReviewQueue.clear(ctx)
        LocalReviewQueue.add(ctx, pkg, label, title, text, notiTime)
        val item = LocalReviewQueue.getAll(ctx).first()
        return runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.AI) }
    }

    private fun monthlyItem(name: String, l: Account, r: Account, amount: Long, due: String) = Item(
        JSONObject()
            .put("item_id", "m1").put("l_account", l.what).put("l_account_id", l.id)
            .put("r_account", r.what).put("r_account_id", r.id)
            .put("item", name).put("money", amount.toString()).put("due_date", due)
    )

    private fun entry(id: String, l: Account, r: Account, item: String, amount: Long) = Entry(
        JSONObject()
            .put("entry_id", id).put("entry_date", "20261215.0001")
            .put("l_account", l.what).put("l_account_id", l.id)
            .put("r_account", r.what).put("r_account_id", r.id)
            .put("item", item).put("money", amount.toString()).put("memo", "")
            .put("app_id", "").put("total", "")
    )

    private fun lastStages() = AiClassificationLog.getAll(ctx).last().stages

    // ---------- A4: monthly match needs a clue beyond amount and due day ----------

    @Test
    fun monthly_merchantNamedInText_isReady() {
        monthly = listOf(monthlyItem("아파트관리비", housing, bank, 150_000, "20261222"))
        extractAnswer = """{"kind": "지출", "merchant": "아파트관리", "amount": 150000}"""
        val r = classify("com.example.wallet", "월렛", "출금 알림",
            "[출금] 150,000원 잔액 9,438,610원 12/21 09:00 아파트관리")
        assertEquals(Source.MONTHLY, r.source)
        assertEquals(State.READY, r.state)
        assertEquals(housing.id, r.leftAccountId)
        assertEquals(bank.id, r.rightAccountId)
    }

    @Test
    fun monthly_amountAndDateOnly_isAmbiguousSuggestion() {
        monthly = listOf(monthlyItem("아파트관리비", housing, bank, 150_000, "20261222"))
        extractAnswer = """{"kind": "지출", "merchant": "홍길동", "amount": 150000}"""
        val r = classify("com.example.wallet", "월렛", "출금 알림",
            "[출금] 150,000원 잔액 9,438,610원 12/21 09:00 홍길동")
        assertEquals(Source.MONTHLY, r.source)
        assertEquals(State.AMBIGUOUS, r.state)
        // The pair is still suggested so one tap on [이대로 확정] books it.
        assertEquals(housing.id, r.leftAccountId)
        assertEquals(bank.id, r.rightAccountId)
        assertTrue(r.confidence < 1.0)
        assertTrue(lastStages().any { it.label == "monthly_match" && it.response!!.contains("AMBIGUOUS") })
    }

    @Test
    fun monthly_notifyingBankOwnsTheItemAccount_isReady() {
        monthly = listOf(monthlyItem("가계대출", housing, bank, 1_000_000, "20261221"))
        extractAnswer = """{"kind": "지출", "merchant": "SB9301", "amount": 1000000}"""
        val r = classify("com.smg.spbs", "MG새마을금고", "MG새마을금고",
            "[출금] 1,000,000원 잔액 9,888,610원 12/21 06:52 SB9301")
        assertEquals(Source.MONTHLY, r.source)
        assertEquals(State.READY, r.state)
    }

    @Test
    fun monthly_cardNamedInNotification_isReady() {
        monthly = listOf(monthlyItem("구독_휴대폰보험", goods, card, 7_900, "20261222"))
        extractAnswer = """{"kind": "지출", "merchant": "민팃(주)", "amount": 7900}"""
        val r = classify("com.hanaskcard.paycla", "하나카드", "자동납부 요금 정상승인 안내",
            "[민팃(주)] 자동납부 요금 정상승인 안내 7,900원")
        assertEquals(Source.MONTHLY, r.source)
        assertEquals(State.READY, r.state)
    }

    // ---------- due day: four days either side ----------

    private fun mgWithdrawal(): BankNotificationClassifier.Result {
        extractAnswer = """{"kind": "지출", "merchant": "SB9301", "amount": 1000000}"""
        return classify("com.smg.spbs", "MG새마을금고", "MG새마을금고",
            "[출금] 1,000,000원 잔액 9,888,610원 12/21 06:52 SB9301")
    }

    @Test
    fun monthly_dueDayUpToFourDaysAway_matches_fiveDoesNot() {
        // Notified on the 21st.
        for (due in listOf("20261217", "20261225")) {
            monthly = listOf(monthlyItem("가계대출", housing, bank, 1_000_000, due))
            assertEquals(due, Source.MONTHLY, mgWithdrawal().source)
        }
        for (due in listOf("20261216", "20261226")) {
            monthly = listOf(monthlyItem("가계대출", housing, bank, 1_000_000, due))
            assertTrue(due, mgWithdrawal().source != Source.MONTHLY)
        }
    }

    @Test
    fun monthly_severalFit_theNamedOrTheOnlyNearOneWins() {
        val near = monthlyItem("가계대출", housing, bank, 1_000_000, "20261221")
        val far = monthlyItem("월세", goods, bank, 1_000_000, "20261225")
        monthly = listOf(far, near)
        assertEquals("가계대출", mgWithdrawal().merchant)

        // The notification names the farther one.
        monthly = listOf(near, monthlyItem("구독_SB9301", goods, bank, 1_000_000, "20261225"))
        assertEquals("구독_SB9301", mgWithdrawal().merchant)

        // Nothing tells them apart.
        monthly = listOf(far, monthlyItem("가계대출", housing, bank, 1_000_000, "20261218"))
        assertTrue(mgWithdrawal().source != Source.MONTHLY)
    }

    @Test
    fun monthlyTransfer_needsTheSameAccountsAndASimilarAmountAndDay() {
        fun find(mi: Item, inflow: Account? = bank, outflow: Account? = card) =
            BankNotificationClassifier.findMonthlyTransfer(listOf(mi), notiTime, 500_000.0, inflow?.id, outflow?.id)
        val fits = monthlyItem("적금", bank, card, 500_000, "20261225")
        assertEquals(fits, find(fits))
        assertEquals("an unread account is not compared", fits, find(fits, inflow = null))
        assertEquals("reversed", null, find(fits, inflow = card, outflow = bank))
        assertEquals(null, find(monthlyItem("적금", bank, card, 500_000, "20261226")))
        assertEquals(null, find(monthlyItem("적금", bank, card, 600_000, "20261221")))
        assertEquals("not a transfer", null,
            find(monthlyItem("월세", housing, card, 500_000, "20261221"), inflow = null))
    }

    // ---------- A3: similarity never invents an income account ----------

    @Test
    fun similarity_incomeNotification_expenseEntryMatch_isNotReady() {
        entries = listOf(entry("9001", goods, bank, "홍길동 선물", 50_000))
        extractAnswer = """{"kind": "수입", "merchant": "홍길동", "amount": 50000}"""
        similarityAnswer = """{"best_match_entry_id": "9001", "confidence": "high"}"""
        val r = classify("com.example.wallet", "월렛", "입금 알림",
            "[입금] 50,000원 잔액 1,050,000원 12/21 09:00 홍길동")
        assertNotEquals(State.READY, r.state)
        assertNotEquals(otherIncome.id, r.rightAccountId)
        assertNotEquals(salary.id, r.rightAccountId)
        assertTrue(lastStages().any { it.label == "similarity_kind_mismatch" })
    }

    @Test
    fun similarity_incomeNotification_entryNamingAnIncomeAccount_usesThatAccount() {
        entries = listOf(entry("9001", goods, bank, "급여 정산", 50_000))
        extractAnswer = """{"kind": "수입", "merchant": "급여 정산", "amount": 50000}"""
        similarityAnswer = """{"best_match_entry_id": "9001", "confidence": "high"}"""
        val r = classify("com.example.wallet", "월렛", "입금 알림",
            "[입금] 50,000원 잔액 1,050,000원 12/21 09:00 급여 정산")
        assertEquals(Source.AI_SIMILARITY, r.source)
        assertEquals(bank.id, r.leftAccountId)
        assertEquals(salary.id, r.rightAccountId)
    }
}
