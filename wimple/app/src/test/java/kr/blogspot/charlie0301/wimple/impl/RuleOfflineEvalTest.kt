package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.ShadowEvalDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * Issue #26 stage 4-4: offline replay of the device's confirmed history through the rule
 * engine, as a phone without AI would have seen it (local-only: needs the git-ignored
 * golden-local dataset).
 *
 * Each confirmed extraction example, oldest first, is classified by the rule engine against a
 * mapping table that starts empty; the booked accounts are the device's mapping for the
 * example's merchant. The prediction is scored like shadow mode, then the rule engine learns
 * the booking. Writes `build/reports/rule_offline_eval.txt` and checks the stage-2 criteria
 * that a replay can measure.
 */
@RunWith(RobolectricTestRunner::class)
class RuleOfflineEvalTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @After
    fun restore() {
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
    }

    @Test
    fun localDeviceHistory_ruleEngineMeetsCriteria() {
        val f = File("src/test/golden-local/ai_replay.json")
        assumeTrue("no local golden dataset", f.exists())
        val d = JSONObject(f.readText(Charsets.UTF_8))
        val accounts = d.getJSONArray("accounts").objects().map {
            Account(it.getString("what"), it.getString("id"), it.optString("type", "account"),
                it.getString("title"), "", "", "", "")
        }
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = accounts
            override fun entries() = emptyList<Entry>()
            override fun monthlyItems() = emptyList<Item>()
        }
        var modelCalls = 0
        BankNotificationClassifier.modelGateway = { modelCalls++; null }

        val truth = d.getJSONArray("mappings").objects().associateBy(
            { MerchantMappingDBHandler.normalize(it.getString("merchant")) to it.getString("kind") },
            { it.getString("l_id") to it.getString("r_id") }
        )
        val rule = MerchantMappingDBHandler(ctx, "offline_eval.db").also { it.clear() }
        LocalReviewQueue.clear(ctx)

        val verdicts = ArrayList<String>()
        val details = ArrayList<String>()
        var untitledSkipped = 0
        var amountChecked = 0
        var amountOk = 0
        val examples = d.getJSONArray("examples").objects().sortedBy { it.optLong("last_used") }
        for ((i, e) in examples.withIndex()) {
            val booked = truth[MerchantMappingDBHandler.normalize(e.getString("merchant")) to e.getString("kind")]
                ?: continue
            val title = e.optString("title")
            val item = LocalReviewQueue.ReviewItem(
                id = "ex$i", time = e.optLong("last_used"), packageName = "", appLabel = "",
                title = title, text = e.getString("text"), classificationJson = null
            )
            // Old rows lost their title; a card amount lives only there. On a device the title
            // is always present, so such rows are left out rather than counted as misses.
            if (title.isBlank() && RuleBasedExtractor.extract("", item.text) == null) {
                untitledSkipped++
                continue
            }
            val (r, _) = runBlocking { BankNotificationClassifier.classifyShadow(ctx, item, rule) }
            if (title.isNotBlank()) {
                amountChecked++
                if (r.amount?.toLong() == e.getLong("amount")) amountOk++
            }
            val v = ShadowMode.verdictFor(r, booked.first, booked.second)
            verdicts.add(v)
            if (v == ShadowEvalDBHandler.VERDICT_WRONG_READY || v == ShadowEvalDBHandler.VERDICT_WRONG) {
                fun t(id: String?) = accounts.firstOrNull { it.id == id }?.title
                details.add("$v ${r.source} merchant=\"${r.merchant}\" kind=${r.kind} " +
                    "predicted=${t(r.leftAccountId)}/${t(r.rightAccountId)} " +
                    "booked=${t(booked.first)}/${t(booked.second)} (confirmed merchant \"${e.getString("merchant")}\") " +
                    "| ${title.take(20)} / ${e.getString("text").replace("\n", " ").take(60)}")
            }
            val l = accounts.firstOrNull { it.id == booked.first } ?: continue
            val rr = accounts.firstOrNull { it.id == booked.second } ?: continue
            val key = r.merchant
            val kind = r.kind
            if (key != null && kind != null && !r.refund &&
                BankNotificationClassifier.isLearnable(ctx, key, null, accounts, ClassifierEngine.RULE)
            ) rule.upsert(key, kind, l.what, l.id, rr.what, rr.id)
        }

        val n = verdicts.size
        fun c(v: String) = verdicts.count { it == v }
        val hits = c(ShadowEvalDBHandler.VERDICT_HIT_READY) + c(ShadowEvalDBHandler.VERDICT_HIT_AMBIGUOUS)
        val ready = c(ShadowEvalDBHandler.VERDICT_HIT_READY) + c(ShadowEvalDBHandler.VERDICT_WRONG_READY)
        val curve = verdicts.chunked(100).map { b ->
            b.count { it == ShadowEvalDBHandler.VERDICT_HIT_READY || it == ShadowEvalDBHandler.VERDICT_HIT_AMBIGUOUS } * 100 / b.size
        }
        val report = buildString {
            appendLine("rule engine offline replay: $n bookings ($untitledSkipped untitled rows without an amount left out)")
            appendLine("amount accuracy: $amountOk/$amountChecked")
            appendLine("auto-classified: $hits/$n")
            appendLine("READY predictions: $ready, wrong among them: ${c(ShadowEvalDBHandler.VERDICT_WRONG_READY)}")
            verdicts.groupingBy { it }.eachCount().toSortedMap().forEach { (k, v) -> appendLine("  $k $v") }
            appendLine("auto-classified per 100: ${curve.joinToString(" → ") { "$it%" }}")
            val half = n / 2
            appendLine("auto-classified first half / second half: " +
                "${verdicts.subList(0, half).count { it.startsWith("HIT") } * 100 / half.coerceAtLeast(1)}% / " +
                "${verdicts.subList(half, n).count { it.startsWith("HIT") } * 100 / (n - half).coerceAtLeast(1)}%")
            appendLine()
            details.forEach { appendLine(it) }
            appendLine()
            rule.findAll().sortedByDescending { it.hitCount }.take(30).forEach {
                appendLine("mapping \"${it.merchantNorm}\" ${it.kind} hits=${it.hitCount} " +
                    "${accounts.firstOrNull { a -> a.id == it.lAccountId }?.title}/${accounts.firstOrNull { a -> a.id == it.rAccountId }?.title}")
            }
        }
        File("build/reports").mkdirs()
        File("build/reports/rule_offline_eval.txt").writeText(report, Charsets.UTF_8)
        println(report)

        assertTrue("model called", modelCalls == 0)
        assertTrue("amount accuracy $amountOk/$amountChecked", amountOk >= amountChecked * 0.98)
        assertTrue("READY wrong ${c(ShadowEvalDBHandler.VERDICT_WRONG_READY)}/$ready",
            c(ShadowEvalDBHandler.VERDICT_WRONG_READY) <= ready * 0.02)
        fun rate(part: List<String>) = part.count {
            it == ShadowEvalDBHandler.VERDICT_HIT_READY || it == ShadowEvalDBHandler.VERDICT_HIT_AMBIGUOUS
        }.toDouble() / part.size.coerceAtLeast(1)
        val firstHalf = rate(verdicts.subList(0, n / 2))
        val secondHalf = rate(verdicts.subList(n / 2, n))
        assertTrue("auto-classified should rise: $firstHalf → $secondHalf", secondHalf > firstHalf)
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
