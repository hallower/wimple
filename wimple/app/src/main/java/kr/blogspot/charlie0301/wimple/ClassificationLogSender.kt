package kr.blogspot.charlie0301.wimple

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import kr.blogspot.charlie0301.wimple.impl.AiLogConsentManager

/**
 * The classification-log consent dialog (issue #26: one dialog for AI and confirmed-entry
 * classification). Shown automatically from the review screen when [AiLogConsentManager]
 * says so, or on demand from settings ("분류 로그 보내기").
 */
object ClassificationLogSender {

    /** Automatic prompt from the review screen: send / skip once / never ask. */
    fun maybePrompt(activity: Activity) {
        if (!AiLogConsentManager.shouldPrompt(activity)) return
        AiLogConsentManager.markShown(activity)
        dialog(activity)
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
        dialog(activity)
            .setPositiveButton(R.string.local_review_send_log_send) { _, _ -> send(activity) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun dialog(activity: Activity): AlertDialog.Builder {
        // Preview: the first 300 chars of the log, so the user sees what would be sent.
        val preview = AiClassificationLog.exportJson(activity).take(300) + "\n…"
        return AlertDialog.Builder(activity)
            .setTitle(R.string.ai_log_consent_title)
            .setMessage(activity.getString(R.string.ai_log_consent_message, preview))
    }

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
