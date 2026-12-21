package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.Source
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Issue #26 stage 4: rule-engine quality (owner name, spread keys, layout words, verbs). */
@RunWith(RobolectricTestRunner::class)
class RuleQualityTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun account(what: String, id: String, title: String) =
        Account(what, id, "account", title, "", "", "", "")

    private val mg = account("assets", "x4", "새마을금고1234")
    private val sc = account("assets", "x353", "SC은행567")
    private val isa = account("assets", "x70", "증권ISA078")
    private val food = account("expenses", "x41", "식비")
    private val loan = account("expenses", "x60", "대출이자")
    private val saving = account("assets", "x61", "적금")
    private val accounts = listOf(mg, sc, isa, food, loan, saving)

    private val t0 = 1_797_814_800_000L
    private lateinit var mappings: MerchantMappingDBHandler

    @Before
    fun setUp() {
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = accounts
            override fun entries() = emptyList<Entry>()
            override fun monthlyItems() = emptyList<Item>()
        }
        BankNotificationClassifier.modelGateway = { error("rule engine called the model") }
        BankNotificationClassifier.clock = { t0 }
        OwnerNames.whooingName = { null }
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().clear().commit()
        mappings = MerchantMappingDBHandler(ctx).also { it.clear() }
        LocalReviewQueue.clear(ctx)
    }

    @After
    fun tearDown() {
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
        OwnerNames.whooingName = { null }
    }

    private fun queue(text: String, time: Long = t0, title: String = "MG새마을금고"): LocalReviewQueue.ReviewItem {
        LocalReviewQueue.add(ctx, "com.smg.spbs", "MG새마을금고", title, text, time)
        return LocalReviewQueue.getAll(ctx).first { it.time == time && it.text == text }
    }

    private fun classify(item: LocalReviewQueue.ReviewItem) =
        runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.RULE) }

    private fun learn(key: String, kind: String, l: Account, r: Account, times: Int = 1) =
        repeat(times) { mappings.upsert(key, kind, l.what, l.id, r.what, r.id) }

    // -------------------- owner name --------------------

    @Test
    fun ownerName_learnedFromBothLegsOfAMergedTransfer() {
        val out = queue("[출금] 10,000원 1234-56-78****-9 잔액 800,000원 12/21 10:00 홍길동")
        val inn = queue("[입금] 10,000원 567-**-***** 12/21 10:00 홍길동", t0 + 5_000)
        assertEquals(setOf("홍길동"), OwnerNames.learnFromMergedTransfer(ctx, listOf(out, inn)))
        assertTrue(OwnerNames.isOwner(ctx, "홍길동"))
        assertTrue("masked form", OwnerNames.isOwner(ctx, "홍*동"))
        assertFalse(OwnerNames.isOwner(ctx, "김철수"))
    }

    @Test
    fun ownerName_notLearnedWhenLegsNameDifferentPeople() {
        val out = queue("[출금] 10,000원 1234-56-78****-9 잔액 800,000원 12/21 10:00 홍길동")
        val inn = queue("[입금] 10,000원 567-**-***** 12/21 10:00 김철수", t0 + 5_000)
        assertTrue(OwnerNames.learnFromMergedTransfer(ctx, listOf(out, inn)).isEmpty())
        assertTrue(OwnerNames.names(ctx).isEmpty())
    }

    @Test
    fun ownerName_whooingNameCountsWhenItLooksLikeAName() {
        OwnerNames.whooingName = { "홍길동" }
        assertTrue(OwnerNames.isOwner(ctx, "홍길동"))
        OwnerNames.whooingName = { "hong123" }
        assertFalse(OwnerNames.isOwner(ctx, "hong123"))
    }

    @Test
    fun ownerName_isNotLearnedOrLookedUpByTheRuleEngine_butAiKeepsIt() {
        OwnerNames.whooingName = { "홍길동" }
        assertFalse(BankNotificationClassifier.isLearnable(ctx, "홍길동", null, accounts, ClassifierEngine.RULE))
        assertTrue(BankNotificationClassifier.isLearnable(ctx, "홍길동", null, accounts, ClassifierEngine.AI))

        learn("홍길동", "expense", loan, mg, times = 2)
        val r = classify(queue("[출금] 502,120원 1234-56-78****-9 잔액 1,352,599원 12/21 10:00 홍길동"))
        assertNotEquals(Source.MAPPING, r.source)
    }

    @Test
    fun cleanupV2_dropsOwnerMappingsOnRuleDevicesOnly() {
        OwnerNames.whooingName = { "홍길동" }
        learn("홍길동", "expense", loan, mg)
        learn("편의점알파", "expense", food, mg)
        LearningDataCleanup.run(ctx, accounts, ClassifierEngine.AI)
        assertNotNull(mappings.find("홍길동", "expense"))
        LearningDataCleanup.run(ctx, accounts, ClassifierEngine.RULE)
        assertNull(mappings.find("홍길동", "expense"))
        assertNotNull(mappings.find("편의점알파", "expense"))
        assertEquals(2, LearningDataCleanup.VERSION)
    }

    // -------------------- spread keys --------------------

    @Test
    fun keyBookedWithThreeAccountPairs_isNotUsed() {
        learn("김철수", "expense", loan, mg)
        learn("김철수", "expense", saving, mg)
        learn("김철수", "expense", food, mg, times = 2)
        assertEquals(3, mappings.distinctPairCount("김철수"))
        val r = classify(queue("[출금] 100,000원 1234-56-78****-9 잔액 1,000원 12/21 10:00 김철수"))
        assertNotEquals(Source.MAPPING, r.source)
    }

    @Test
    fun keyBookedWithTwoAccountPairs_isStillUsed() {
        learn("김철수", "expense", loan, mg)
        learn("김철수", "expense", food, mg, times = 2)
        val r = classify(queue("[출금] 100,000원 1234-56-78****-9 잔액 1,000원 12/21 10:00 김철수"))
        assertEquals(Source.MAPPING, r.source)
        assertEquals(food.id, r.leftAccountId)
    }

    // -------------------- layout words and account pieces --------------------

    @Test
    fun layoutWords_areNeverMerchants() {
        assertTrue(RuleBasedExtractor.isStopWord("누적이용금액"))
        assertTrue(RuleBasedExtractor.isStopWord("하나매출취소"))
        assertFalse(RuleBasedExtractor.isStopWord("편의점알파"))
        assertNull(RuleBasedExtractor.merchant("신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액").first)
    }

    @Test
    fun layoutWordMapping_doesNotMatchEveryCardBody() {
        learn("누적이용금액", "expense", food, mg, times = 3)
        val r = classify(queue("편의점베타 / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원",
            title = "(결제) 3,500원"))
        assertNotEquals(Source.MAPPING, r.source)
    }

    @Test
    fun piecesOfOwnAccountTitles_areNoise() {
        assertTrue(BankNotificationClassifier.isRuleNoise("새마을", accounts))
        assertTrue(BankNotificationClassifier.isRuleNoise("ISA", accounts))
        assertFalse(BankNotificationClassifier.isRuleNoise("월드비전", accounts))
        assertFalse(BankNotificationClassifier.isLearnable(ctx, "새마을", null, accounts, ClassifierEngine.RULE))
    }

    // -------------------- movement verbs --------------------

    @Test
    fun movementVerbs_giveTheKind() {
        assertEquals("expense", RuleBasedExtractor.extract("토스", "김철수님께 12,000원 송금했어요")?.fields?.kind)
        assertEquals("income", RuleBasedExtractor.extract("토스", "김철수님이 12,000원 보냈어요. 12,000원 받았어요")?.fields?.kind)
        assertEquals("expense", RuleBasedExtractor.extract("페이", "페이머니 50,000원 충전 완료")?.fields?.kind)
        assertNull(RuleBasedExtractor.extract("", "환전 12,000원 12/21 10:00"))
    }
}
