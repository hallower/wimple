package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Issue #26 §6: when the classification-log send prompt may appear. */
@RunWith(RobolectricTestRunner::class)
class AiLogConsentManagerTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val day = 24L * 3600 * 1000
    private val t0 = 1_797_814_800_000L

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().clear().commit()
        AiClassificationLog.clear(ctx)
        AiLogConsentManager.resetProcessState()
    }

    private fun result(state: String, reason: String? = null, amount: Double? = null, engine: String = "rule") =
        JSONObject().apply {
            put("state", state)
            put("engine", engine)
            reason?.let { put("reason", it) }
            amount?.let { put("amount", it) }
        }.toString()

    private fun log(n: Int, resultJson: String, prefilterStage: Boolean = false) = repeat(n) {
        AiClassificationLog.record(ctx, AiClassificationLog.Entry(
            timestamp = t0, packageName = "pkg", appLabel = "bank", notiTitle = "", notiText = "text",
            stages = if (prefilterStage) listOf(AiClassificationLog.Stage("prefilter", "", "SKIP")) else emptyList(),
            resultJson = resultJson, durationMs = 1
        ))
    }

    private val ok get() = result("READY", amount = 1000.0)
    private val extractFailed get() = result("UNPARSED", BankNotificationClassifier.REASON_EXTRACT_FAILED)
    private val noMapping get() = result("UNPARSED", BankNotificationClassifier.REASON_NO_MAPPING, 1000.0)

    /** Start the in-use clock at t0 and return a time [days] later. */
    private fun startUse(days: Long = 15): Long {
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, t0))
        return t0 + days * day
    }

    @Test
    fun manyFailures_afterMinimumUse_prompts() {
        log(35, ok); log(15, extractFailed)
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, startUse()))
    }

    @Test
    fun fullLogAlone_noLongerPrompts() {
        log(90, ok)
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, startUse()))
    }

    @Test
    fun beforeFourteenDays_neverPrompts() {
        log(35, ok); log(15, extractFailed)
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, startUse(days = 13)))
    }

    @Test
    fun fewerThanThirtyCountedRuns_neverPrompts() {
        log(15, extractFailed); log(40, ok, prefilterStage = true)
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, startUse()))
    }

    @Test
    fun noMappingAndPrefilter_areNotFailures() {
        log(20, ok); log(30, noMapping); log(30, result("UNPARSED", BankNotificationClassifier.REASON_PREFILTER), prefilterStage = true)
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, startUse()))
    }

    @Test
    fun failuresBelowThirtyPercent_doNotPrompt() {
        log(36, ok); log(14, extractFailed)
        assertFalse("14 < 15", AiLogConsentManager.shouldPrompt(ctx, startUse()))
    }

    @Test
    fun legacyUnparsedWithoutAmount_isAFailure_withAmountIsNot() {
        val legacyFail = JSONObject().put("state", "UNPARSED").toString()
        val legacyMiss = JSONObject().put("state", "UNPARSED").put("amount", 1000.0).toString()
        assertTrue(AiLogConsentManager.isFailure(entry(legacyFail)))
        assertFalse(AiLogConsentManager.isFailure(entry(legacyMiss)))
        assertTrue(AiLogConsentManager.isFailure(entry(result("ERROR"))))
    }

    private fun entry(json: String) = AiClassificationLog.Entry(t0, "pkg", "bank", "", "", emptyList(), json, 1)

    @Test
    fun dismissals_needTwentyInThirtyDays() {
        log(40, ok)
        val now = startUse()
        repeat(19) { AiLogConsentManager.recordDismissal(ctx, now - it * 1000L) }
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, now))
        AiLogConsentManager.recordDismissal(ctx, now)
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, now))
    }

    @Test
    fun interval_isNinetyDays_andOncePerProcess() {
        log(35, ok); log(15, extractFailed)
        val now = startUse()
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, now))
        AiLogConsentManager.markShown(ctx, now)
        assertFalse("same process", AiLogConsentManager.shouldPrompt(ctx, now + 100 * day))

        AiLogConsentManager.resetProcessState()
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, now + 89 * day))
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, now + 91 * day))
    }

    @Test
    fun twoSkipsInARow_stretchIntervalTo180Days_sendResets() {
        log(35, ok); log(15, extractFailed)
        val now = startUse()
        AiLogConsentManager.markShown(ctx, now)
        AiLogConsentManager.recordSkip(ctx)
        AiLogConsentManager.recordSkip(ctx)
        AiLogConsentManager.resetProcessState()
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, now + 120 * day))
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, now + 181 * day))

        AiLogConsentManager.recordSent(ctx)
        assertTrue(AiLogConsentManager.shouldPrompt(ctx, now + 91 * day))
    }

    @Test
    fun neverAsk_wins() {
        log(35, ok); log(15, extractFailed)
        val now = startUse()
        AiLogConsentManager.neverAsk(ctx)
        assertFalse(AiLogConsentManager.shouldPrompt(ctx, now))
    }

    @Test
    fun engineCounts_treatsMissingEngineAsAi() {
        log(2, result("READY", engine = "rule"))
        log(1, JSONObject().put("state", "READY").toString())
        assertEquals("ai 1, rule 2", AiLogConsentManager.engineCounts(ctx))
    }
}
