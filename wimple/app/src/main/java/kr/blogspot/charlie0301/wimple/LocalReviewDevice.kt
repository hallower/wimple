package kr.blogspot.charlie0301.wimple

import android.content.Context
import kr.blogspot.charlie0301.wimple.impl.ClassifierEngine
import kr.blogspot.charlie0301.wimple.impl.ClassifierEngineSelector
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability

/**
 * Issue #26: the "이 기기" line shown with the automatic notification entry feature. The feature
 * has one name on every device; this line says how this device classifies.
 */
object LocalReviewDevice {

    fun line(ctx: Context, status: GenAiAvailability.Status = GenAiAvailability.check(ctx)): String =
        ctx.getString(
            when {
                GenAiAvailability.isUsable(status) -> R.string.local_review_device_ai
                status == GenAiAvailability.Status.UNAVAILABLE -> R.string.local_review_device_rule
                else -> R.string.local_review_device_checking
            }
        )

    /** Whether notifications are classified with on-device AI here (time-to-classify notices). */
    fun usesAi(ctx: Context): Boolean = ClassifierEngineSelector.current(ctx) == ClassifierEngine.AI
}
