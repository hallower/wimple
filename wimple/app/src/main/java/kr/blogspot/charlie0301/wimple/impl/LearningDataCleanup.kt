package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.model.Account

/**
 * One-time removal of learned rows keyed on something that isn't a merchant — bank/app
 * names ("mg새마을금고" → 용돈), account names ("입출금통장"), the "계좌이체" fallback label and
 * parse debris ("11.19", masked account numbers). Learning no longer writes such rows and the
 * classifier ignores them, so this only clears what earlier versions stored.
 *
 * Bump [VERSION] when [BankNotificationClassifier.isUnlearnableMerchant] gains rules that
 * should also be applied to stored data.
 *
 * v2 (issue #26 stage 4): on a device classifying with the rule engine, also drop mappings
 * keyed on the user's own name ([OwnerNames]). AI devices keep them, so AI results don't
 * change.
 */
object LearningDataCleanup {

    private const val LOG_TAG = "LearningDataCleanup"
    private const val KEY_DONE_VERSION = "pref_learningDataCleanupVersion"
    internal const val VERSION = 2

    data class Removed(val mappings: Int, val examples: Int)

    /** Runs the cleanup once per [VERSION]. Does disk I/O — call off the main thread. */
    fun runIfNeeded(
        ctx: Context,
        accounts: Collection<Account>,
        engine: ClassifierEngine = ClassifierEngineSelector.current(ctx)
    ): Removed? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (prefs.getInt(KEY_DONE_VERSION, 0) >= VERSION) return null
        val removed = run(ctx, accounts, engine)
        prefs.edit().putInt(KEY_DONE_VERSION, VERSION).apply()
        Log.i(LOG_TAG, "removed ${removed.mappings} mappings, ${removed.examples} examples")
        return removed
    }

    fun run(
        ctx: Context,
        accounts: Collection<Account>,
        engine: ClassifierEngine = ClassifierEngine.AI
    ): Removed {
        val owners = if (engine == ClassifierEngine.RULE) OwnerNames.names(ctx) else emptySet()
        val mappingDb = MerchantMappingDBHandler(ctx)
        val mappings = mappingDb.findAll()
            .filter {
                BankNotificationClassifier.isUnlearnableMerchant(it.merchantNorm, null, accounts) ||
                    OwnerNames.matches(owners, it.merchantNorm)
            }
            .count { mappingDb.delete(it.merchantNorm, it.kind) }

        val exampleDb = ExtractionExampleDBHandler(ctx)
        val examples = exampleDb.findAll()
            .filter { BankNotificationClassifier.isUnlearnableMerchant(it.merchant, null, accounts) }
            .count { exampleDb.delete(it.notificationText, it.kind) }

        return Removed(mappings, examples)
    }
}
