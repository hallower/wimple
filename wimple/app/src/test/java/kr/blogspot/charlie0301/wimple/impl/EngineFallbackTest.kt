package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Issue #26: a phone whose on-device model is not ready (DOWNLOADABLE / DOWNLOADING) gets no
 * answer from the AI engine; that row is classified with the rule engine instead. A phone with
 * the model ready (AVAILABLE) keeps the AI result as is.
 */
@RunWith(RobolectricTestRunner::class)
class EngineFallbackTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private val card = Account("liabilities", "x34", "account", "하나카드_하나1*2*", "", "", "", "")
    private val food = Account("expenses", "x41", "account", "식비", "", "", "", "")

    @Before
    fun setUp() {
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = listOf(card, food)
            override fun entries() = emptyList<Entry>()
            override fun monthlyItems() = emptyList<Item>()
        }
        // The model never answers.
        BankNotificationClassifier.modelGateway = { null }
        MerchantMappingDBHandler(ctx).clear()
        AiClassificationLog.clear(ctx)
        LocalReviewQueue.clear(ctx)
    }

    @After
    fun tearDown() {
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        prefs().edit().clear().apply()
    }

    private fun prefs() = PreferenceManager.getDefaultSharedPreferences(ctx)

    private fun classifyWithStatus(status: GenAiAvailability.Status): BankNotificationClassifier.Result {
        prefs().edit().putString("pref_genaiCachedStatus", status.name).apply()
        LocalReviewQueue.add(ctx, "com.hanaskcard.paycla", "하나카드", "(결제) 3,500원",
            "편의점알파 / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원", 1_797_814_800_000L)
        val item = LocalReviewQueue.getAll(ctx).first()
        return runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.AI) }
    }

    private fun loggedFallback() =
        AiClassificationLog.getAll(ctx).last().stages.any { it.label == "engine_fallback" }

    @Test
    fun modelDownloadable_noAnswer_fallsBackToRule() {
        val r = classifyWithStatus(GenAiAvailability.Status.DOWNLOADABLE)
        assertEquals("rule", r.engine)
        assertEquals(3500.0, r.amount!!, 0.0)
        assertEquals("편의점알파", r.merchant)
        assertTrue(loggedFallback())
    }

    @Test
    fun modelDownloading_noAnswer_fallsBackToRule() {
        val r = classifyWithStatus(GenAiAvailability.Status.DOWNLOADING)
        assertEquals("rule", r.engine)
        assertTrue(loggedFallback())
    }

    @Test
    fun modelAvailable_noAnswer_keepsAiResult() {
        val r = classifyWithStatus(GenAiAvailability.Status.AVAILABLE)
        assertEquals("ai", r.engine)
        assertEquals(State.UNPARSED, r.state)
        assertFalse(loggedFallback())
    }
}
