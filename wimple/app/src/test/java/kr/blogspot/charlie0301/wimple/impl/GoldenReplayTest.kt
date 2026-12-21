package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.security.MessageDigest

/**
 * Issue #26 stage 0: golden replay of the AI classification cascade.
 *
 * Each case replays one notification through [BankNotificationClassifier.classify] with the
 * model answers recorded in the fixture (extract / similarity), fixed account / entry /
 * monthly-item / mapping / example state and a fixed clock. The result JSON and the SHA-256
 * of every prompt sent to the model are compared with the expected file, so any later change
 * that alters what the AI path returns — or what it asks the model — fails here.
 *
 * Datasets:
 *  - `src/test/resources/golden/ai_replay.json`: hand-written, anonymized, committed.
 *  - `src/test/golden-local/ai_replay.json`: built from a real device by
 *    `tools/build_golden_local.py`. Personal financial data — git-ignored, and the test is
 *    skipped when the file is absent.
 *
 * Regenerate expected files (only when a change to AI behavior is intended):
 *   GOLDEN_RECORD=1 ./gradlew :app:testDebugUnitTest --tests '*GoldenReplayTest*'
 */
@RunWith(RobolectricTestRunner::class)
class GoldenReplayTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @After
    fun restoreSeams() {
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
        setShadow(false)
    }

    private fun setShadow(on: Boolean) =
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putBoolean(ShadowMode.KEY_DEV_SHADOW, on).commit()

    @Test
    fun curatedDataset_aiResultsAndPromptsUnchanged() {
        replay(File("src/test/resources/golden/ai_replay.json"),
            File("src/test/resources/golden/ai_replay.expected.json"))
    }

    @Test
    fun localDeviceDataset_aiResultsAndPromptsUnchanged() {
        val fixture = File("src/test/golden-local/ai_replay.json")
        assumeTrue("no local golden dataset", fixture.exists())
        replay(fixture, File("src/test/golden-local/ai_replay.expected.json"))
    }

    // Issue #26 stage 2: the shadow rule-engine pass, run inline right after each AI pass,
    // must change neither the AI result nor the prompts (any model call it made would show up
    // in the recorded prompt list).

    @Test
    fun curatedDataset_withShadowMode_aiResultsAndPromptsUnchanged() {
        replay(File("src/test/resources/golden/ai_replay.json"),
            File("src/test/resources/golden/ai_replay.expected.json"), shadow = true)
    }

    @Test
    fun localDeviceDataset_withShadowMode_aiResultsAndPromptsUnchanged() {
        val fixture = File("src/test/golden-local/ai_replay.json")
        assumeTrue("no local golden dataset", fixture.exists())
        replay(fixture, File("src/test/golden-local/ai_replay.expected.json"), shadow = true)
    }

    // -------------------- harness --------------------

    private fun replay(fixtureFile: File, expectedFile: File, shadow: Boolean = false) {
        val fixture = JSONObject(fixtureFile.readText(Charsets.UTF_8))
        seed(fixture)
        ShadowMode.mappings(ctx).clear()
        ShadowMode.evals(ctx).clear()
        ShadowMode.launcher = { block -> runBlocking { block() } }
        setShadow(shadow)

        val actual = JSONObject()
        val cases = fixture.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            actual.put(c.getString("name"), runCase(c))
        }

        // With shadow on, every case left a rule-engine prediction; with it off, none.
        val predictions = ShadowMode.evals(ctx).findAll().size
        if (shadow) assertTrue("no shadow predictions recorded", predictions > 0)
        else assertEquals(0, predictions)

        if (System.getenv("GOLDEN_RECORD") == "1") {
            if (shadow) return
            expectedFile.parentFile?.mkdirs()
            expectedFile.writeText(actual.toString(2), Charsets.UTF_8)
            return
        }
        assertTrue("missing ${expectedFile.path}; run with GOLDEN_RECORD=1", expectedFile.exists())
        val expected = JSONObject(expectedFile.readText(Charsets.UTF_8))
        assertEquals("case set changed", expected.keyList().toSet(), actual.keyList().toSet())
        for (name in expected.keys()) {
            val e = expected.getJSONObject(name)
            val a = actual.getJSONObject(name)
            assertEquals("result of $name", canonical(e.getJSONObject("result")), canonical(a.getJSONObject("result")))
            assertEquals("prompts of $name", e.getJSONArray("prompts").toString(), a.getJSONArray("prompts").toString())
        }
    }

    private fun runCase(c: JSONObject): JSONObject {
        val responses = c.optJSONObject("responses") ?: JSONObject()
        val prompts = JSONArray()
        BankNotificationClassifier.modelGateway = { prompt ->
            val stage = if (prompt.startsWith(EXTRACT_PROMPT_PREFIX)) "extract" else "similarity"
            prompts.put("$stage:${sha256(prompt)}")
            if (responses.has(stage) && !responses.isNull(stage)) responses.getString(stage) else null
        }
        val now = c.optLong("now", c.getJSONObject("item").getLong("time") + 60_000L)
        BankNotificationClassifier.clock = { now }

        LocalReviewQueue.clear(ctx)
        val queue = c.optJSONArray("queue") ?: JSONArray()
        val all = ArrayList<JSONObject>()
        for (i in 0 until queue.length()) all.add(queue.getJSONObject(i))
        all.add(c.getJSONObject("item"))
        all.sortBy { it.getLong("time") }
        for (q in all) {
            LocalReviewQueue.add(ctx, q.getString("pkg"), q.getString("label"),
                q.optString("title"), q.getString("text"), q.getLong("time"))
        }
        val target = c.getJSONObject("item")
        val item = LocalReviewQueue.getAll(ctx).first {
            it.time == target.getLong("time") && it.text == target.getString("text")
        }

        val result = runBlocking { BankNotificationClassifier.classify(ctx, item, ClassifierEngine.AI) }
        return JSONObject().put("result", JSONObject(result.toJson())).put("prompts", prompts)
    }

    private fun seed(f: JSONObject) {
        val accounts = f.arr("accounts").objects().map {
            Account(it.getString("what"), it.getString("id"), it.optString("type", "account"),
                it.getString("title"), "", "", "", "")
        }
        val entries = f.arr("entries").objects().map { Entry(it) }
        // Server-row shape (item_id, l_account…, money, due_date) so due_date drives Item.date.
        val monthly = f.arr("monthly").objects().map { Item(it) }
        BankNotificationClassifier.environment = object : BankNotificationClassifier.Environment {
            override fun accounts() = accounts
            override fun entries() = entries
            override fun monthlyItems() = monthly
        }

        val mappings = MerchantMappingDBHandler(ctx)
        mappings.clear()
        f.arr("mappings").objects().forEach {
            mappings.restore(MerchantMappingDBHandler.Mapping(
                it.getString("merchant"), it.getString("kind"),
                it.getString("l_type"), it.getString("l_id"),
                it.getString("r_type"), it.getString("r_id"),
                it.optLong("last_used", 1L), it.optInt("hits", 1)))
        }
        val examples = ExtractionExampleDBHandler(ctx)
        examples.clear()
        f.arr("examples").objects().forEach {
            examples.restore(ExtractionExampleDBHandler.Example(
                it.getString("text"), it.getString("kind"), it.getString("merchant"),
                it.getLong("amount"), it.optLong("last_used", 1L), it.optInt("hits", 1),
                it.optString("title")))
        }
    }

    // Field order in toJson() is not part of the contract; compare sorted. `engine` and
    // `reason` were added after the baseline (issue #26 stage 1) and are checked elsewhere.
    private fun canonical(o: JSONObject): String =
        o.keyList().filterNot { it in ADDED_AFTER_BASELINE }.sorted()
            .joinToString(",") { k -> "$k=${o.get(k)}" }

    private fun JSONObject.keyList(): List<String> = keys().asSequence().toList()
    private fun JSONObject.arr(name: String): JSONArray = optJSONArray(name) ?: JSONArray()
    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    companion object {
        // First words of the extract prompt (BankNotificationClassifier.extractFields).
        private const val EXTRACT_PROMPT_PREFIX = "한국어 은행 알림에서"
        private val ADDED_AFTER_BASELINE = setOf("engine", "reason")
    }
}
