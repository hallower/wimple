package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.UserInfoDBHandler

/**
 * Issue #26 stage 4: the user's own name as bank notifications print it. A transfer between
 * the user's own accounts names the user as the counterparty on both legs ("… 홍길동"); keyed
 * as a merchant it maps one name to every account pair the user ever moved money between,
 * so the rule engine must never learn or look it up.
 *
 * Learned from the transfers the user merges in the review screen: a name printed on both
 * legs is the owner's. The Whooing user name counts too when it looks like a Korean name.
 * Masked forms ("홍*동", "홍길*") match a known name of the same length. Stored in default
 * preferences, so logout clears it.
 *
 * Applied to the rule engine only; the AI engine's behavior is unchanged.
 */
object OwnerNames {

    private const val KEY_NAMES = "pref_ownerNames"
    private val PERSON_NAME_REGEX = Regex("^[가-힣]{2,4}$")

    /** Seam for tests: the Whooing user name. */
    @androidx.annotation.VisibleForTesting
    internal var whooingName: (Context) -> String? = { ctx ->
        runCatching { UserInfoDBHandler(ctx).get()?.name }.getOrNull()
    }

    fun names(ctx: Context): Set<String> {
        val stored = PreferenceManager.getDefaultSharedPreferences(ctx)
            .getStringSet(KEY_NAMES, emptySet()).orEmpty()
        val whooing = whooingName(ctx)?.let(::key)?.takeIf { PERSON_NAME_REGEX.matches(it) }
        return if (whooing != null) stored + whooing else stored
    }

    fun isOwner(ctx: Context, name: String?): Boolean = matches(names(ctx), name)

    internal fun matches(names: Set<String>, name: String?): Boolean {
        if (name.isNullOrBlank() || names.isEmpty()) return false
        val k = key(name)
        return names.any { it == k || maskedMatch(k, it) }
    }

    /**
     * The user merged [legs] into one own-account transfer. A person-like counterparty that
     * appears on both legs is recorded as the owner's name. Returns the names added.
     */
    fun learnFromMergedTransfer(ctx: Context, legs: List<LocalReviewQueue.ReviewItem>): Set<String> {
        if (legs.size < 2) return emptySet()
        val perLeg = legs.map { leg -> counterparty(leg)?.let(::key) }
        val first = perLeg.first() ?: return emptySet()
        if (!PERSON_NAME_REGEX.matches(first)) return emptySet()
        if (!perLeg.drop(1).all { it != null && (it == first || maskedMatch(it, first)) }) return emptySet()
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val stored = prefs.getStringSet(KEY_NAMES, emptySet()).orEmpty()
        if (first in stored) return emptySet()
        prefs.edit().putStringSet(KEY_NAMES, HashSet(stored + first)).apply()
        return setOf(first)
    }

    private fun counterparty(item: LocalReviewQueue.ReviewItem): String? =
        RuleBasedExtractor.merchant(item.text).first

    private fun key(s: String) = MerchantMappingDBHandler.normalize(s).replace(" ", "")

    /** "홍*동" / "홍길*" against "홍길동": same length, every unmasked letter equal. */
    private fun maskedMatch(masked: String, name: String): Boolean =
        masked.contains('*') && masked.length == name.length &&
            masked.indices.all { masked[it] == '*' || masked[it] == name[it] }
}
