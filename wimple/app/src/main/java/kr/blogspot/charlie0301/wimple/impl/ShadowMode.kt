package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kr.blogspot.charlie0301.wimple.BuildConfig
import kr.blogspot.charlie0301.wimple.R
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.Result
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Issue #26 shadow mode ("확정 기반 섀도 테스트"): on an AI phone, also classify each
 * notification with the rule engine and score it against what the user books, so the rule
 * engine can be measured in real use without a phone that lacks AI.
 *
 * Isolation from the real path:
 *  - Runs only in debug builds with the dev toggle on.
 *  - Runs after the AI result exists, on its own coroutine; every failure is swallowed.
 *  - Reads and learns only `wimple_shadow.db` (its own mapping table, starting empty, plus
 *    `shadow_eval`). Never the real mappings, extraction examples, review queue or AI log.
 *  - Never calls the model (the rule engine has no model call).
 */
object ShadowMode {

    const val KEY_DEV_SHADOW = "pref_devShadowRule"

    const val VIA_CONFIRM = "confirm"
    const val VIA_MANUAL = "manual"
    const val VIA_MERGE = "merge"
    const val VIA_DISMISS = "dismiss"
    const val VIA_DELETE = "delete"
    const val VIA_DROP_DUPLICATE = "drop_duplicate"

    private const val LOG_TAG = "ShadowMode"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How shadow work is started; tests run it inline. */
    @VisibleForTesting
    internal var launcher: (suspend () -> Unit) -> Unit = { block -> scope.launch { block() } }

    fun isEnabled(ctx: Context): Boolean =
        BuildConfig.DEBUG &&
            PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(KEY_DEV_SHADOW, false)

    fun mappings(ctx: Context) = MerchantMappingDBHandler(ctx, ShadowEvalDBHandler.DB_NAME)

    fun evals(ctx: Context) = ShadowEvalDBHandler(ctx)

    /** Logout: drop the shadow data with the other classification data. Never creates the file. */
    fun clear(ctx: Context) {
        if (!ctx.getDatabasePath(ShadowEvalDBHandler.DB_NAME).exists()) return
        mappings(ctx).clear()
        evals(ctx).clear()
    }

    // -------------------- classification --------------------

    /** After the AI pass: record what the rule engine would have shown for [item]. */
    internal fun launch(ctx: Context, item: LocalReviewQueue.ReviewItem, aiResult: Result) {
        val app = ctx.applicationContext
        guarded("predict ${item.id}") { predict(app, item, aiResult) }
    }

    internal suspend fun predict(ctx: Context, item: LocalReviewQueue.ReviewItem, aiResult: Result) {
        val started = System.currentTimeMillis()
        val mappings = mappings(ctx)
        val (rule, stages) = BankNotificationClassifier.classifyShadow(ctx, item, mappings)
        val x = RuleBasedExtractor.extract(item.title, item.text)
        evals(ctx).savePrediction(
            ShadowEvalDBHandler.Prediction(
                itemId = item.id,
                notiTime = item.time,
                packageName = item.packageName,
                appLabel = item.appLabel,
                title = item.title,
                text = item.text,
                ruleKind = x?.fields?.kind,
                ruleMerchant = x?.fields?.merchant,
                ruleAmount = x?.fields?.amount,
                ruleName = x?.merchantRule,
                ruleJson = rule.toJson(),
                aiJson = aiResult.toJson(),
                stagesJson = stagesJson(stages),
                shadowMappings = mappings.findAll().size,
                classifiedAt = started,
                durationMs = System.currentTimeMillis() - started
            )
        )
    }

    // -------------------- outcomes --------------------

    /**
     * The user booked [itemId] with [left]/[right] ([via]: one-tap confirm or manual entry).
     * Scores the shadow prediction and learns the shadow mapping the way the rule engine would
     * on a phone without AI: keyed on the rule result's merchant and kind.
     */
    fun onBooked(
        ctx: Context,
        itemId: String,
        via: String,
        kind: String?,
        merchant: String?,
        amount: Double?,
        left: Account,
        right: Account,
        partnerItemId: String? = null
    ) {
        if (!isEnabled(ctx)) return
        val app = ctx.applicationContext
        guarded("booked $itemId") { book(app, itemId, via, kind, merchant, amount, left, right, partnerItemId) }
    }

    /** The two legs of a transfer were merged into one booking. Nothing is learned. */
    fun onMerged(ctx: Context, itemIds: List<String>, amount: Double, left: Account, right: Account) {
        if (!isEnabled(ctx)) return
        val app = ctx.applicationContext
        guarded("merged $itemIds") {
            val evals = evals(app)
            itemIds.forEach { id ->
                val row = evals.find(id) ?: return@forEach
                evals.resolve(id, outcome(ShadowEvalDBHandler.VERDICT_TRANSFER_PAIR, VIA_MERGE,
                    "transfer", null, amount, left, right, row.prediction))
            }
        }
    }

    /** The row left the queue without a booking. */
    fun onIgnored(ctx: Context, itemId: String, via: String) {
        if (!isEnabled(ctx)) return
        val app = ctx.applicationContext
        guarded("ignored $itemId") {
            evals(app).resolve(itemId, ShadowEvalDBHandler.Outcome(ShadowEvalDBHandler.VERDICT_IGNORED, via))
        }
    }

    internal fun book(
        ctx: Context,
        itemId: String,
        via: String,
        kind: String?,
        merchant: String?,
        amount: Double?,
        left: Account,
        right: Account,
        partnerItemId: String?
    ) {
        val evals = evals(ctx)
        val row = evals.find(itemId) ?: return
        if (row.outcome != null) return
        val rule = Result.fromJson(row.prediction.ruleJson)
        val verdict = if (partnerItemId != null) ShadowEvalDBHandler.VERDICT_TRANSFER_PAIR
        else verdictFor(rule, left.id, right.id)
        evals.resolve(itemId, outcome(verdict, via, kind, merchant, amount, left, right, row.prediction))
        partnerItemId?.let { pid ->
            evals.find(pid)?.let { p ->
                evals.resolve(pid, outcome(ShadowEvalDBHandler.VERDICT_TRANSFER_PAIR, via,
                    kind, merchant, amount, left, right, p.prediction))
            }
        }
        learn(ctx, rule, row.prediction.appLabel, left, right)
    }

    /** Mirror of the real confirm paths' learning, against the shadow mapping table. */
    private fun learn(ctx: Context, rule: Result?, appLabel: String, left: Account, right: Account) {
        val key = rule?.merchant?.takeIf { it.isNotBlank() } ?: return
        val kind = rule.kind?.takeIf { it.isNotBlank() } ?: return
        if (rule.refund) return
        val accounts = BankNotificationClassifier.currentAccounts()
        if (!BankNotificationClassifier.isLearnable(ctx, key, appLabel, accounts, ClassifierEngine.RULE)) return
        mappings(ctx).upsert(key, kind, left.what, left.id, right.what, right.id)
    }

    internal fun verdictFor(rule: Result?, leftId: String, rightId: String): String {
        if (rule == null || rule.state == State.UNPARSED || rule.state == State.ERROR ||
            rule.leftAccountId.isNullOrBlank() || rule.rightAccountId.isNullOrBlank()
        ) return ShadowEvalDBHandler.VERDICT_NO_MAPPING
        val match = rule.leftAccountId == leftId && rule.rightAccountId == rightId
        return if (rule.state == State.READY) {
            if (match) ShadowEvalDBHandler.VERDICT_HIT_READY else ShadowEvalDBHandler.VERDICT_WRONG_READY
        } else {
            if (match) ShadowEvalDBHandler.VERDICT_HIT_AMBIGUOUS else ShadowEvalDBHandler.VERDICT_WRONG
        }
    }

    private fun outcome(
        verdict: String,
        via: String,
        kind: String?,
        merchant: String?,
        amount: Double?,
        left: Account,
        right: Account,
        p: ShadowEvalDBHandler.Prediction
    ) = ShadowEvalDBHandler.Outcome(
        verdict = verdict,
        via = via,
        kind = kind,
        merchant = merchant,
        amount = amount,
        leftAccountId = left.id,
        rightAccountId = right.id,
        amountOk = amount?.takeIf { it > 0.0 }?.let { booked ->
            p.ruleAmount?.let { abs(it - booked) < 0.5 } ?: false
        }
    )

    // -------------------- summary --------------------

    /** One line for the dev option, or null when nothing has been recorded. */
    fun summary(ctx: Context): String? {
        if (!ctx.getDatabasePath(ShadowEvalDBHandler.DB_NAME).exists()) return null
        val s = evals(ctx).stats()
        if (s.total == 0) return null
        val v = summaryValues(s)
        return ctx.getString(R.string.dev_shadow_summary_format,
            v.recorded, v.booked, v.amountAccuracy, v.autoRate, v.wrongRate, v.readyWrongRate)
    }

    /** Values of [R.string.dev_shadow_summary_format]. Rates are over booked rows. */
    internal data class SummaryValues(
        val recorded: Int,
        val booked: Int,
        val amountAccuracy: String,
        /** (HIT_READY + HIT_AMBIGUOUS) / booked. */
        val autoRate: String,
        /** (WRONG + WRONG_READY) / booked. */
        val wrongRate: String,
        /** WRONG_READY / READY predictions. */
        val readyWrongRate: String
    )

    internal fun summaryValues(s: ShadowEvalDBHandler.Stats): SummaryValues {
        fun pct(n: Int, d: Int) = if (d == 0) "-" else "${n * 100 / d}%"
        val ready = (s.byVerdict[ShadowEvalDBHandler.VERDICT_HIT_READY] ?: 0) + s.readyWrong
        return SummaryValues(
            recorded = s.total,
            booked = s.booked,
            amountAccuracy = pct(s.amountOk, s.amountChecked),
            autoRate = pct(s.hits, s.booked),
            wrongRate = pct(s.wrong, s.booked),
            readyWrongRate = pct(s.readyWrong, ready)
        )
    }

    private fun stagesJson(stages: List<AiClassificationLog.Stage>): String = JSONArray().apply {
        stages.forEach {
            put(JSONObject().put("label", it.label).put("input", it.prompt).put("output", it.response))
        }
    }.toString()

    private fun guarded(what: String, block: suspend () -> Unit) {
        launcher {
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(LOG_TAG, "shadow $what failed", t)
            }
        }
    }
}
