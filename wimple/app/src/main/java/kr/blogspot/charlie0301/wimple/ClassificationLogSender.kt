package kr.blogspot.charlie0301.wimple

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import kr.blogspot.charlie0301.wimple.impl.AiLogConsentManager
import java.lang.ref.WeakReference

/**
 * The classification-log consent dialog (issue #26: one dialog for AI and confirmed-entry
 * classification). Shown automatically from the review screen when [AiLogConsentManager]
 * says so, or on demand from settings ("분류 로그 보내기").
 */
object ClassificationLogSender {

    /**
     * The screen a decision is being made for in [maybePrompt]; a second resume of that same
     * screen meanwhile does not start another. Kept per screen, and weakly: a decision left
     * hanging by a screen that is gone must not silence the prompt on the next one.
     */
    private var decidingFor: WeakReference<Activity>? = null

    /**
     * Automatic prompt from the review screen: send / skip once / never ask. The decision
     * parses the whole log (up to ~1 MB of JSON), so it is made off the main thread; the
     * dialog is shown only if the screen is still in front when it is ready.
     */
    fun maybePrompt(activity: Activity) {
        val owner = activity as? LifecycleOwner
        if (owner == null) {
            if (AiLogConsentManager.shouldPrompt(activity)) showPrompt(activity, preview(activity))
            return
        }
        if (decidingFor?.get() === activity) return
        decidingFor = WeakReference(activity)
        owner.lifecycleScope.launch {
            try {
                val preview = withContext(Dispatchers.IO) {
                    if (AiLogConsentManager.shouldPrompt(activity)) preview(activity) else null
                } ?: return@launch
                if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                showPrompt(activity, preview)
            } finally {
                if (decidingFor?.get() === activity) decidingFor = null
            }
        }
    }

    private fun showPrompt(activity: Activity, preview: String) {
        AiLogConsentManager.markShown(activity)
        dialog(activity, preview)
            .setPositiveButton(R.string.ai_log_consent_agree) { _, _ -> send(activity) }
            .setNeutralButton(R.string.ai_log_consent_skip_once) { _, _ ->
                AiLogConsentManager.recordSkip(activity)
            }
            .setNegativeButton(R.string.ai_log_consent_never) { _, _ ->
                AiLogConsentManager.neverAsk(activity)
            }
            .show()
    }

    /** The user asked to send the log from settings. */
    fun showOnDemand(activity: Activity) {
        if (AiClassificationLog.getAll(activity).isEmpty()) {
            Toast.makeText(activity, R.string.local_review_send_log_empty, Toast.LENGTH_SHORT).show()
            return
        }
        dialog(activity, preview(activity))
            .setPositiveButton(R.string.local_review_send_log_send) { _, _ -> send(activity) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The first 300 chars of the log, so the user sees what would be sent. */
    private fun preview(activity: Activity): String =
        AiClassificationLog.exportJson(activity).take(300) + "\n…"

    private fun dialog(activity: Activity, preview: String): AlertDialog.Builder =
        AlertDialog.Builder(activity)
            .setTitle(R.string.ai_log_consent_title)
            .setMessage(activity.getString(R.string.ai_log_consent_message, preview))

    private fun send(activity: Activity) {
        val intent = AiLogConsentManager.buildEmailIntent(activity)
        // No resolveActivity() gate: under package visibility it answered null for every mail
        // app and the log could never be sent. The chooser resolves on its own; a device with
        // no mail app at all throws, which is the only "no email app" case.
        // createChooser() never throws: with no mail app it shows an empty chooser. The
        // manifest <queries> entries make this lookup answer truthfully on Android 11+.
        val canSend = activity.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
        if (!canSend) {
            Toast.makeText(activity, R.string.ai_log_consent_no_email_app, Toast.LENGTH_LONG).show()
            return
        }
        try {
            activity.startActivity(
                Intent.createChooser(intent, activity.getString(R.string.dev_ai_log_export_chooser))
            )
            AiLogConsentManager.recordSent(activity)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.ai_log_consent_no_email_app, Toast.LENGTH_LONG).show()
        }
    }
}
