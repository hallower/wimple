package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.impl.ClassificationBackupManager
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Restoring classification data when automatic notification entry is turned on.
 *
 * After a reinstall the app no longer owns the backup file it wrote to Documents/Wimple, and
 * without storage permission MediaStore doesn't list it, so [ClassificationBackupManager]
 * can't find it. When the lookup finds nothing the user is asked to choose the file in the
 * system file picker (Storage Access Framework), which needs no permission.
 */
object BackupRestoreOffer {

    /** Set once the offer has been made, so turning the feature off and on doesn't repeat it. */
    private const val KEY_OFFERED = "pref_classificationBackupRestoreOffered"

    private val pickerSeq = AtomicInteger()

    /**
     * Called as automatic entry is turned on. When nothing has been learned yet, offers a
     * restore once: the backup found by name, or else a file the user picks. [then] runs when
     * the offer is settled (restored, skipped or not needed) and continues the enable flow.
     */
    fun offerOnEnable(activity: AppCompatActivity, then: () -> Unit) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        if (prefs.getBoolean(KEY_OFFERED, false)) {
            then()
            return
        }
        activity.lifecycleScope.launch {
            val ctx = activity.applicationContext
            val (hasData, found) = withContext(Dispatchers.IO) {
                val learned = MerchantMappingDBHandler(ctx).findAll().isNotEmpty() ||
                    ExtractionExampleDBHandler(ctx).findAll().isNotEmpty()
                learned to (if (learned) null else ClassificationBackupManager.findExistingBackupUri(ctx))
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (hasData) {
                then()
                return@launch
            }
            prefs.edit().putBoolean(KEY_OFFERED, true).apply()
            if (found != null) {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.backup_restore_prompt_title)
                    .setMessage(R.string.backup_restore_prompt_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.backup_restore_prompt_restore) { _, _ ->
                        restoreFrom(activity, found, then)
                    }
                    .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ -> then() }
                    .show()
            } else {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.backup_pick_prompt_title)
                    .setMessage(R.string.backup_pick_prompt_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.backup_pick_prompt_pick) { _, _ ->
                        pickAndRestore(activity, then)
                    }
                    .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ -> then() }
                    .show()
            }
        }
    }

    /**
     * Opens the system file picker at Documents/Wimple and restores the chosen file. [then]
     * runs afterwards whatever happened (cancelled, not a backup, restored).
     */
    fun pickAndRestore(activity: AppCompatActivity, then: () -> Unit = {}) {
        // Registered on the registry directly (not in onCreate) so it can be launched from a
        // dialog at any time; unregistered as soon as the result arrives.
        var launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register(
            "backup_pick_${pickerSeq.incrementAndGet()}", OpenBackupDocument()
        ) { uri ->
            launcher?.unregister()
            if (uri == null) then() else restoreFrom(activity, uri, then)
        }
        try {
            launcher.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
        } catch (_: Exception) {
            launcher.unregister()
            Toast.makeText(activity, R.string.backup_pick_no_picker, Toast.LENGTH_LONG).show()
            then()
        }
    }

    private fun restoreFrom(activity: AppCompatActivity, uri: Uri, then: () -> Unit) {
        val ctx = activity.applicationContext
        activity.lifecycleScope.launch {
            val json = ClassificationBackupManager.readBackupJson(ctx, uri)
            val message = when {
                json == null -> ctx.getString(R.string.bank_noti_backup_restore_failed)
                !isBackupJson(json) -> ctx.getString(R.string.backup_pick_not_a_backup)
                else -> ClassificationBackupManager.restore(ctx, json)?.let { restoreMessage(ctx, it) }
                    ?: ctx.getString(R.string.bank_noti_backup_restore_failed)
            }
            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
            then()
        }
    }

    /** What a restore did, for the user: counts of rows written, rows skipped, or a refusal. */
    fun restoreMessage(ctx: Context, r: ClassificationBackupManager.RestoreResult): String = when {
        r.otherUser -> ctx.getString(R.string.bank_noti_backup_restore_other_user)
        r.skipped > 0 -> ctx.getString(
            R.string.bank_noti_backup_restore_result_skipped, r.mappingsRestored, r.examplesRestored, r.skipped
        )
        else -> ctx.getString(R.string.bank_noti_backup_restore_result, r.mappingsRestored, r.examplesRestored)
    }

    internal fun isBackupJson(json: String): Boolean = runCatching {
        val root = JSONObject(json)
        root.has("merchantMappings") || root.has("extractionExamples")
    }.getOrDefault(false)

    /** The file picker, opened at Documents/Wimple where the app writes its backup. */
    private class OpenBackupDocument : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent =
            super.createIntent(context, input).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    putExtra(
                        DocumentsContract.EXTRA_INITIAL_URI,
                        DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:Documents/Wimple"
                        )
                    )
                }
            }
    }
}
