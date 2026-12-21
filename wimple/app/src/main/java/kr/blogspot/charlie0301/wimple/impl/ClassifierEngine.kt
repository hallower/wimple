package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.BuildConfig
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability

/**
 * Issue #26: how a notification is classified.
 *
 * - [AI]: the existing cascade with Gemini Nano extraction and similarity.
 * - [RULE]: "확정 내역 기반 자동 분류" — rule-based extraction and the user's confirmed
 *   history (merchant mapping) only; no model call.
 */
enum class ClassifierEngine(val wire: String) {
    AI("ai"),
    RULE("rule");

    companion object {
        fun fromWire(raw: String?): ClassifierEngine? = values().firstOrNull { it.wire == raw }
    }
}

object ClassifierEngineSelector {

    /** Debug builds only: "auto" (default), "ai" or "rule". */
    const val KEY_DEV_FORCED_ENGINE = "pref_devClassifierEngine"

    fun current(ctx: Context): ClassifierEngine {
        if (BuildConfig.DEBUG) {
            val forced = PreferenceManager.getDefaultSharedPreferences(ctx)
                .getString(KEY_DEV_FORCED_ENGINE, null)
            ClassifierEngine.fromWire(forced)?.let { return it }
        }
        return select(GenAiAvailability.check(ctx))
    }

    /**
     * Only a device known to lack on-device AI gets the rule engine. UNKNOWN (availability
     * not checked yet) keeps AI, which is what every classification did before this engine
     * existed, so AI phones never change behavior.
     */
    internal fun select(status: GenAiAvailability.Status): ClassifierEngine =
        if (status == GenAiAvailability.Status.UNAVAILABLE) ClassifierEngine.RULE else ClassifierEngine.AI
}
