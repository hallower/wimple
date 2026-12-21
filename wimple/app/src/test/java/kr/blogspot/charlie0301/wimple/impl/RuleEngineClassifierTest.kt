package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.Source
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Issue #26 stage 1: classification with [ClassifierEngine.RULE] (no model calls). */
@RunWith(RobolectricTestRunner::class)
class RuleEngineClassifierTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun account(what: String, id: String, title: String) =
        Account(what, id, "account", title, "", "", "", "")

    private val mg = account("assets", "x4", "새마을금고1234")
    private val sc = account("assets", "x353", "SC은행567")
    private val hanaCard = account("liabilities", "x34", "하나카드_하나1*2*")
    private val food = account("expenses", "x41", "식비")
    private val housing = account("expenses", "x59", "주거비")
    private val donation = account("expenses", "x54", "기부")
    private val accounts = listOf(mg, sc, hanaCard, food, housing, donation)

    private val t0 = 1_797_814_800_000L
    private var modelCalls = 0
    private lateinit var mappings: MerchantMappingDBHandler

    @Before
    fun setUp() {
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = accounts
            override fun entries() = emptyList<Entry>()
            override fun monthlyItems() = emptyList<Item>()
        }
        BankNotificationClassifier.modelGateway = { modelCalls++; null }
        BankNotificationClassifier.clock = { t0 }
        mappings = MerchantMappingDBHandler(ctx).also { it.clear() }
        LocalReviewQueue.clear(ctx)
    }

    @After
    fun tearDown() {
        assertEquals("RULE engine must never call the model", 0, modelCalls)
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
    }

    private class N(val pkg: String, val label: String, val title: String, val text: String, val time: Long)

    private fun mgN(text: String, time: Long = t0) = N("com.smg.spbs", "MG새마을금고", "MG새마을금고", text, time)
    private fun cardN(title: String, text: String, time: Long = t0) =
        N("com.hanaskcard.paycla", "하나카드", title, text, time)

    /** Queue [others] + [target] and classify [target] with the rule engine. */
    private fun classify(target: N, vararg others: N): BankNotificationClassifier.Result {
        LocalReviewQueue.clear(ctx)
        (others.toList() + target).sortedBy { it.time }.forEach {
            LocalReviewQueue.add(ctx, it.pkg, it.label, it.title, it.text, it.time)
        }
        val item = LocalReviewQueue.getAll(ctx).first { it.time == target.time && it.text == target.text }
        return runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.RULE) }
    }

    private fun learn(merchant: String, kind: String, l: Account, r: Account, times: Int) =
        repeat(times) { mappings.upsert(merchant, kind, l.what, l.id, r.what, r.id) }

    private val card = "편의점알파 / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원"

    // -------------------- mapping --------------------

    @Test
    fun noMapping_cardPayment_accountSideOnly_noModelCall() {
        val r = classify(cardN("(결제) 3,500원", card))
        assertEquals("rule", r.engine)
        assertEquals("expense", r.kind)
        assertEquals("편의점알파", r.merchant)
        assertEquals(3500.0, r.amount!!, 0.0)
        // The card account is named in the body; the category side is left for the user.
        assertEquals(Source.ACCOUNT_DIRECT, r.source)
        assertEquals(State.AMBIGUOUS, r.state)
    }

    @Test
    fun noMapping_noAccountNamed_isUnparsedWithNoMappingReason() {
        val r = classify(N("pkg.unknown", "알수없는은행", "", "[출금] 12,000원 낯선가게", t0))
        assertEquals(State.UNPARSED, r.state)
        assertEquals(BankNotificationClassifier.REASON_NO_MAPPING, r.reason)
        assertEquals("낯선가게", r.merchant)
        assertEquals(12000.0, r.amount!!, 0.0)
    }

    @Test
    fun mappingConfirmedOnce_isAmbiguous() {
        learn("편의점알파", "expense", food, hanaCard, times = 1)
        val r = classify(cardN("(결제) 3,500원", card))
        assertEquals(Source.MAPPING, r.source)
        assertEquals(State.AMBIGUOUS, r.state)
        assertEquals(food.id, r.leftAccountId)
        assertEquals(hanaCard.id, r.rightAccountId)
    }

    @Test
    fun mappingConfirmedTwice_isReady() {
        learn("편의점알파", "expense", food, hanaCard, times = 2)
        val r = classify(cardN("(결제) 3,500원", card))
        assertEquals(Source.MAPPING, r.source)
        assertEquals(State.READY, r.state)
    }

    @Test
    fun mappingReconfirmedWithOtherAccounts_startsOverAsAmbiguous() {
        learn("편의점알파", "expense", food, hanaCard, times = 3)
        learn("편의점알파", "expense", housing, hanaCard, times = 1)
        val r = classify(cardN("(결제) 3,500원", card))
        assertEquals(State.AMBIGUOUS, r.state)
        assertEquals(housing.id, r.leftAccountId)
    }

    @Test
    fun outflowBookedAsTransfer_kindFallbackHits() {
        learn("월드비전", "transfer", donation, mg, times = 2)
        val r = classify(mgN("[출금] 40,000원 1234-56-78****-9 잔액 145,711원 12/21 02:29 월드비전"))
        assertEquals(Source.MAPPING, r.source)
        assertEquals("transfer", r.kind)
        assertEquals(State.READY, r.state)
    }

    @Test
    fun mappingKeyPrintedInBody_hitsWhenExtractedMerchantDiffers() {
        learn("아파트관리", "expense", housing, mg, times = 2)
        val r = classify(mgN("[출금] 150,000원 1234-56-78****-9 잔액 9,438,610원 12/21 09:00 아파트관리 12월분"))
        assertEquals(Source.MAPPING, r.source)
        assertEquals(housing.id, r.leftAccountId)
    }

    @Test
    fun mappingKeyInsideAnotherWord_doesNotHit() {
        learn("관리비", "expense", housing, mg, times = 2)
        val r = classify(mgN("[출금] 860,000원 1234-56-78****-9 잔액 8,672,063원 11/23 09:26 생활비관리비"))
        assertNotEquals(Source.MAPPING, r.source)
    }

    @Test
    fun bankNameMappingKey_isIgnored() {
        learn("MG새마을금고", "expense", food, mg, times = 5)
        val r = classify(mgN("[출금] 100,000원 1234-56-78****-9 잔액 59,140원 12/20 09:55"))
        assertNotEquals(Source.MAPPING, r.source)
    }

    // -------------------- shared cascade stages --------------------

    @Test
    fun pairedTransfer_stillDetected() {
        val out = mgN("[출금] 10,000원 1234-56-78****-9 잔액 8,278,610원 12/21 10:00 홍길동", t0)
        val inn = N("com.scbank.ma30", "SC제일은행", "SC제일은행",
            "[입금] 10,000원 마을　홍길동　　 567201**16계좌\n잔액 47,675원 12/21 10:00", t0 + 3)
        val r = classify(out, inn)
        assertEquals(Source.TRANSFER, r.source)
        assertEquals(sc.id, r.leftAccountId)
        assertEquals(mg.id, r.rightAccountId)
    }

    @Test
    fun easyPayCancellation_neverReady_evenWithLearnedMapping() {
        learn("쿠팡", "expense", food, hanaCard, times = 3)
        val r = classify(N("com.nhn.android.search", "네이버페이", "네이버페이",
            "쿠팡에서 결제한 12,000원이 취소되었습니다.", t0))
        assertTrue(r.refund)
        assertNotEquals(State.READY, r.state)
        assertEquals(12000.0, r.amount!!, 0.0)
        // Whatever pair was suggested, the category must not sit on the left (that would be
        // a second expense).
        assertNotEquals(food.id, r.leftAccountId)
    }

    @Test
    fun cardCancellation_reversedAndNeverReady() {
        learn("편의점알파", "expense", food, hanaCard, times = 2)
        val r = classify(cardN("(결제취소) 3,500원", "편의점알파 / 신용(일시불,1*2*) 취소 / 12.21 11:00 / 누적이용금액 4,564,390원"))
        assertTrue(r.refund)
        assertEquals(State.AMBIGUOUS, r.state)
        assertEquals(hanaCard.id, r.leftAccountId)
        assertEquals(food.id, r.rightAccountId)
    }

    @Test
    fun prefilter_reason() {
        val r = classify(cardN("[카드] 결제 금액 할인(예정)", "- '전가맹점' 혜택으로 40원이 할인되어 결제될 예정이에요."))
        assertEquals(State.UNPARSED, r.state)
        assertEquals(BankNotificationClassifier.REASON_PREFILTER, r.reason)
    }

    @Test
    fun extractionFailure_reason() {
        // Passes the prefilter ("환전" is a transaction keyword) but states no direction.
        val r = classify(mgN("환전 12,000원 1234-56-78****-9 12/21 10:00 홍길동"))
        assertEquals(State.UNPARSED, r.state)
        assertEquals(BankNotificationClassifier.REASON_EXTRACT_FAILED, r.reason)
    }

    @Test
    fun resultJson_roundTripsEngineAndReason() {
        val r = classify(N("pkg.unknown", "알수없는은행", "", "[출금] 12,000원 낯선가게", t0))
        val back = BankNotificationClassifier.Result.fromJson(r.toJson())!!
        assertEquals("rule", back.engine)
        assertEquals(BankNotificationClassifier.REASON_NO_MAPPING, back.reason)
    }

    // -------------------- engine selection --------------------

    @Test
    fun selector_onlyUnavailableUsesRule() {
        assertEquals(ClassifierEngine.RULE, ClassifierEngineSelector.select(GenAiAvailability.Status.UNAVAILABLE))
        for (s in listOf(GenAiAvailability.Status.AVAILABLE, GenAiAvailability.Status.DOWNLOADABLE,
            GenAiAvailability.Status.DOWNLOADING, GenAiAvailability.Status.UNKNOWN)) {
            assertEquals(s.name, ClassifierEngine.AI, ClassifierEngineSelector.select(s))
        }
    }

    @Test
    fun selector_debugForcedEngineWins_autoFallsBackToAvailability() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        prefs.edit().putString(ClassifierEngineSelector.KEY_DEV_FORCED_ENGINE, "rule").commit()
        assertEquals(ClassifierEngine.RULE, ClassifierEngineSelector.current(ctx))
        prefs.edit().putString(ClassifierEngineSelector.KEY_DEV_FORCED_ENGINE, "auto").commit()
        // No cached availability → UNKNOWN → AI.
        assertEquals(ClassifierEngine.AI, ClassifierEngineSelector.current(ctx))
        assertNull(ClassifierEngine.fromWire("auto"))
    }
}
