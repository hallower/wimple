package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_HIT_AMBIGUOUS
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_HIT_READY
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_IGNORED
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_NO_MAPPING
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_TRANSFER_PAIR
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_WRONG
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler.Companion.VERDICT_WRONG_READY
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Issue #26 stage 2: shadow mode records a rule-engine prediction next to the AI pass, scores
 * it at booking time and learns only its own mapping table.
 */
@RunWith(RobolectricTestRunner::class)
class ShadowModeTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun account(what: String, id: String, title: String) =
        Account(what, id, "account", title, "", "", "", "")

    private val mg = account("assets", "x4", "새마을금고1234")
    private val sc = account("assets", "x353", "SC은행567")
    private val hanaCard = account("liabilities", "x34", "하나카드_하나1*2*")
    private val food = account("expenses", "x41", "식비")
    private val housing = account("expenses", "x59", "주거비")
    private val accounts = listOf(mg, sc, hanaCard, food, housing)

    private val t0 = 1_797_814_800_000L
    private var modelCalls = 0
    private var accountsThrow = false

    private lateinit var realMappings: MerchantMappingDBHandler
    private lateinit var examples: ExtractionExampleDBHandler

    @Before
    fun setUp() {
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts(): Collection<Account> {
                if (accountsThrow) error("boom")
                return accounts
            }
            override fun entries() = emptyList<Entry>()
            override fun monthlyItems() = emptyList<Item>()
        }
        // The AI pass gets no model answer (extraction fails → UNPARSED); only its call count
        // matters here.
        BankNotificationClassifier.modelGateway = { modelCalls++; null }
        BankNotificationClassifier.clock = { t0 }
        ShadowMode.launcher = { block -> runBlocking { block() } }
        setShadow(true)
        realMappings = MerchantMappingDBHandler(ctx).also { it.clear() }
        examples = ExtractionExampleDBHandler(ctx).also { it.clear() }
        ShadowMode.mappings(ctx).clear()
        ShadowMode.evals(ctx).clear()
        LocalReviewQueue.clear(ctx)
        AiClassificationLog.clear(ctx)
    }

    @After
    fun tearDown() {
        setShadow(false)
        ShadowMode.launcher = { block -> runBlocking { block() } }
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
    }

    private fun setShadow(on: Boolean) =
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putBoolean(ShadowMode.KEY_DEV_SHADOW, on).commit()

    private val evals get() = ShadowMode.evals(ctx)

    private fun card(time: Long, amount: String = "3,500") = Noti(
        "com.hanaskcard.paycla", "하나카드", "(결제) ${amount}원",
        "편의점알파 / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원", time
    )

    private class Noti(val pkg: String, val label: String, val title: String, val text: String, val time: Long)

    /** Queue [n] and run the real (AI) classification pass on it. */
    private fun classify(n: Noti): Pair<LocalReviewQueue.ReviewItem, BankNotificationClassifier.Result> {
        LocalReviewQueue.add(ctx, n.pkg, n.label, n.title, n.text, n.time)
        val item = LocalReviewQueue.getAll(ctx).first { it.time == n.time && it.text == n.text }
        return item to runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.AI) }
    }

    private fun book(item: LocalReviewQueue.ReviewItem, l: Account, r: Account, amount: Double = 3500.0) {
        ShadowMode.onBooked(ctx, item.id, ShadowMode.VIA_CONFIRM, "expense", "편의점알파", amount, l, r)
        LocalReviewQueue.removeById(ctx, item.id)
    }

    private fun ruleResult(itemId: String) =
        BankNotificationClassifier.Result.fromJson(evals.find(itemId)!!.prediction.ruleJson)!!

    // -------------------- isolation --------------------

    @Test
    fun shadowRun_leavesAiResultAndRealStoresUntouched() {
        realMappings.upsert("편의점알파", "expense", food.what, food.id, hanaCard.what, hanaCard.id)
        examples.upsert("기존 예시 본문", "expense", "기존가게", 1000L)
        val mappingsBefore = realMappings.findAll()
        val examplesBefore = examples.findAll()

        setShadow(false)
        val (_, aiOnly) = classify(card(t0))
        val callsWithoutShadow = modelCalls
        LocalReviewQueue.clear(ctx)
        AiClassificationLog.clear(ctx)

        setShadow(true)
        modelCalls = 0
        val (item, ai) = classify(card(t0 + 1000))
        val queueAfterClassify = LocalReviewQueue.getAll(ctx)
        book(item, food, hanaCard)

        assertEquals("AI result with shadow on", aiOnly.toJson(), ai.toJson())
        assertEquals("shadow adds no model call", callsWithoutShadow, modelCalls)
        assertEquals(mappingsBefore, realMappings.findAll())
        assertEquals(examplesBefore, examples.findAll())
        assertEquals("one AI log entry: the AI pass only", 1, AiClassificationLog.getAll(ctx).size)
        assertEquals(listOf(item), queueAfterClassify)

        val row = evals.find(item.id)!!
        assertEquals("rule", ruleResult(item.id).engine)
        assertEquals(ai.toJson(), row.prediction.aiJson)
        assertEquals("편의점알파", row.prediction.ruleMerchant)
        assertEquals(3500.0, row.prediction.ruleAmount!!, 0.0)
        assertEquals("card_slash", row.prediction.ruleName)
        assertEquals(0, row.prediction.shadowMappings)
        // The shadow table starts empty: the real mapping above does not leak into it.
        assertEquals(VERDICT_NO_MAPPING, row.outcome!!.verdict)
        assertEquals(1, ShadowMode.mappings(ctx).findAll().size)
    }

    @Test
    fun shadowOff_recordsNothing() {
        setShadow(false)
        val (item, _) = classify(card(t0))
        ShadowMode.onBooked(ctx, item.id, ShadowMode.VIA_CONFIRM, "expense", "편의점알파", 3500.0, food, hanaCard)
        assertTrue(evals.findAll().isEmpty())
        assertTrue(ShadowMode.mappings(ctx).findAll().isEmpty())
    }

    @Test
    fun manualEntryRerun_isNotAPrediction() {
        LocalReviewQueue.add(ctx, "com.hanaskcard.paycla", "하나카드", "(결제) 3,500원", card(t0).text, t0)
        val item = LocalReviewQueue.getAll(ctx).single()
        runBlocking { BankNotificationClassifier.classifyForManualEntry(ctx, item, ClassifierEngine.AI) }
        assertNull(evals.find(item.id))
    }

    @Test
    fun shadowFailure_isContained() {
        accountsThrow = true
        val (item, ai) = classify(card(t0))
        assertEquals(State.UNPARSED, ai.state)
        assertEquals(State.ERROR, ruleResult(item.id).state)
    }

    // -------------------- scoring and learning --------------------

    @Test
    fun learningCurve_noMappingThenAmbiguousThenReady() {
        val verdicts = (0 until 3).map { i ->
            val (item, _) = classify(card(t0 + i * 60_000L))
            book(item, food, hanaCard)
            evals.find(item.id)!!.outcome!!.verdict
        }
        assertEquals(listOf(VERDICT_NO_MAPPING, VERDICT_HIT_AMBIGUOUS, VERDICT_HIT_READY), verdicts)
        assertEquals(listOf(0, 1, 1), evals.findAll().map { it.prediction.shadowMappings })
        assertEquals(3, ShadowMode.mappings(ctx).find("편의점알파", "expense")!!.hitCount)
        assertTrue("real mappings untouched", realMappings.findAll().isEmpty())
    }

    @Test
    fun bookedWithOtherAccounts_isWrong_andReadyMissIsSeparate() {
        repeat(2) { i -> classify(card(t0 + i * 60_000L)).first.let { book(it, food, hanaCard) } }
        val (ready, _) = classify(card(t0 + 120_000L))
        assertEquals(State.READY, ruleResult(ready.id).state)
        book(ready, housing, hanaCard)
        assertEquals(VERDICT_WRONG_READY, evals.find(ready.id)!!.outcome!!.verdict)

        // Re-learned with other accounts: hit count starts over, so the next one is AMBIGUOUS.
        val (next, _) = classify(card(t0 + 180_000L))
        assertEquals(State.AMBIGUOUS, ruleResult(next.id).state)
        book(next, food, hanaCard)
        assertEquals(VERDICT_WRONG, evals.find(next.id)!!.outcome!!.verdict)
    }

    @Test
    fun amountMismatch_isRecorded() {
        val (item, _) = classify(card(t0))
        book(item, food, hanaCard, amount = 3000.0)
        assertFalse(evals.find(item.id)!!.outcome!!.amountOk!!)
        val stats = evals.stats()
        assertEquals(1, stats.amountChecked)
        assertEquals(0, stats.amountOk)
    }

    @Test
    fun ignored_isRecordedOnce() {
        val (item, _) = classify(card(t0))
        ShadowMode.onIgnored(ctx, item.id, ShadowMode.VIA_DISMISS)
        ShadowMode.onBooked(ctx, item.id, ShadowMode.VIA_CONFIRM, "expense", "편의점알파", 3500.0, food, hanaCard)
        val outcome = evals.find(item.id)!!.outcome!!
        assertEquals(VERDICT_IGNORED, outcome.verdict)
        assertEquals(ShadowMode.VIA_DISMISS, outcome.via)
        assertTrue("an ignored row teaches nothing", ShadowMode.mappings(ctx).findAll().isEmpty())
    }

    @Test
    fun mergedTransfer_marksBothLegs_learnsNothing() {
        val (out, _) = classify(Noti("com.smg.spbs", "MG새마을금고", "MG새마을금고",
            "[출금] 10,000원 1234-56-78****-9 잔액 800,000원 12/21 10:00 홍길동", t0))
        val (inn, _) = classify(Noti("com.scbank.ma30", "SC제일은행", "SC제일은행",
            "[입금] 10,000원 567-**-***** 12/21 10:00 홍길동", t0 + 5_000L))
        ShadowMode.onMerged(ctx, listOf(inn.id, out.id), 10000.0, sc, mg)
        assertEquals(VERDICT_TRANSFER_PAIR, evals.find(inn.id)!!.outcome!!.verdict)
        assertEquals(VERDICT_TRANSFER_PAIR, evals.find(out.id)!!.outcome!!.verdict)
        assertTrue(ShadowMode.mappings(ctx).findAll().isEmpty())
    }

    @Test
    fun verdictFor_coversEveryState() {
        fun r(state: State, l: String?, rr: String?) =
            BankNotificationClassifier.Result(state = state, leftAccountId = l, rightAccountId = rr)
        assertEquals(VERDICT_NO_MAPPING, ShadowMode.verdictFor(null, "a", "b"))
        assertEquals(VERDICT_NO_MAPPING, ShadowMode.verdictFor(r(State.AMBIGUOUS, null, "b"), "a", "b"))
        assertEquals(VERDICT_NO_MAPPING, ShadowMode.verdictFor(r(State.ERROR, "a", "b"), "a", "b"))
        assertEquals(VERDICT_HIT_READY, ShadowMode.verdictFor(r(State.READY, "a", "b"), "a", "b"))
        assertEquals(VERDICT_WRONG_READY, ShadowMode.verdictFor(r(State.READY, "a", "c"), "a", "b"))
        assertEquals(VERDICT_HIT_AMBIGUOUS, ShadowMode.verdictFor(r(State.AMBIGUOUS, "a", "b"), "a", "b"))
        assertEquals(VERDICT_WRONG, ShadowMode.verdictFor(r(State.AMBIGUOUS, "b", "a"), "a", "b"))
    }

    // -------------------- summary and cleanup --------------------

    @Test
    fun summary_reportsRates() {
        repeat(3) { i -> classify(card(t0 + i * 60_000L)).first.let { book(it, food, hanaCard) } }
        classify(card(t0 + 180_000L)).first.let { ShadowMode.onIgnored(ctx, it.id, ShadowMode.VIA_DELETE) }
        val s = evals.stats()
        assertEquals(4, s.total)
        assertEquals(3, s.booked)
        assertEquals(2, s.hits)
        assertEquals(
            ShadowMode.SummaryValues(recorded = 4, booked = 3, amountAccuracy = "100%",
                autoRate = "66%", wrongRate = "0%", readyWrongRate = "0%"),
            ShadowMode.summaryValues(s)
        )
    }

    @Test
    fun clear_dropsShadowData() {
        classify(card(t0)).first.let { book(it, food, hanaCard) }
        ShadowMode.clear(ctx)
        assertTrue(evals.findAll().isEmpty())
        assertTrue(ShadowMode.mappings(ctx).findAll().isEmpty())
        assertEquals(0, evals.stats().total)
    }
}
