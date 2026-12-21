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
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Restoring classification data: on the first launch after an install (once logged in) and
 * when automatic notification entry is turned on.
 *
 * After a reinstall the app no longer owns the backup file it wrote to Documents/Wimple, and
 * without storage permission MediaStore doesn't list it, so [ClassificationBackupManager]
 * can't find it. When the lookup finds nothing the user is asked to choose the file in the
 * system file picker (Storage Access Framework), which needs no permission.
 */
object BackupRestoreOffer {

    /** Set once the offer has been answered, so turning the feature off and on doesn't repeat it. */
    private const val KEY_OFFERED = "pref_classificationBackupRestoreOffered"

    /**
     * Once per install (kept in the auth prefs, which a logout leaves alone): the first-run
     * check for a backup left behind by a previous install.
     */
    private const val KEY_FIRST_RUN_CHECKED = "backup_first_run_checked"

    private val pickerSeq = AtomicInteger()

    /** A backup this user may restore: its file and what it holds. */
    private class Found(val uri: Uri, val rows: Int)

    /**
     * The backup found by name, if it is worth offering: readable, a backup, with rows, and
     * written for this user or before the owner was recorded. Another account's file is not
     * offered at all, rather than offered and then refused.
     */
    private fun findRestorable(ctx: Context): Found? {
        val uri = ClassificationBackupManager.findExistingBackupUri(ctx) ?: return null
        val json = ClassificationBackupManager.readBackupJsonBlocking(ctx, uri) ?: return null
        if (!isBackupJson(json)) return null
        val rows = ClassificationBackupManager.rowCount(json)
        if (rows == 0) return null
        val owner = ClassificationBackupManager.backupUserId(json)
        val me = ClassificationBackupManager.currentUserId()
        if (owner != null && me != null && owner != me) return null
        return Found(uri, rows)
    }

    /**
     * First launch after an install, once the user is logged in (so the backup's owner can be
     * checked): offers to restore a backup a previous install left behind. Skipped when the
     * install already has learned data, which is the case for every update. [then] runs when
     * the offer is settled or not needed.
     */
    fun offerOnFirstRun(activity: AppCompatActivity, then: () -> Unit) {
        val settings = activity.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
        if (settings.getBoolean(KEY_FIRST_RUN_CHECKED, false)) {
            then()
            return
        }
        settings.edit().putBoolean(KEY_FIRST_RUN_CHECKED, true).apply()
        if (ClassificationBackupManager.storageSupport() != ClassificationBackupManager.StorageSupport.SUPPORTED) {
            then()
            return
        }
        activity.lifecycleScope.launch {
            val ctx = activity.applicationContext
            val found = withContext(Dispatchers.IO) {
                if (ClassificationBackupManager.hasLearnedData(ctx)) null else findRestorable(ctx)
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (found == null) {
                then()
                return@launch
            }
            val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
            AlertDialog.Builder(activity)
                .setTitle(R.string.backup_restore_prompt_title)
                .setMessage(R.string.backup_restore_prompt_message)
                .setCancelable(false)
                .setPositiveButton(R.string.backup_restore_prompt_restore) { _, _ ->
                    prefs.edit().putBoolean(KEY_OFFERED, true).apply()
                    restoreFrom(activity, found.uri, then)
                }
                .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ ->
                    // Answered here; the enable flow doesn't ask about the same file again.
                    prefs.edit().putBoolean(KEY_OFFERED, true).apply()
                    then()
                }
                .show()
        }
    }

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
                val learned = ClassificationBackupManager.hasLearnedData(ctx)
                learned to (if (learned) null else findRestorable(ctx))
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (hasData) {
                then()
                return@launch
            }
            // Marked when the user answers, not before: a dialog lost to a recreation is
            // offered again the next time the feature is turned on.
            val settle = { prefs.edit().putBoolean(KEY_OFFERED, true).apply() }
            if (found != null) {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.backup_restore_prompt_title)
                    .setMessage(R.string.backup_restore_prompt_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.backup_restore_prompt_restore) { _, _ ->
                        settle()
                        restoreFrom(activity, found.uri, then)
                    }
                    .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ -> settle(); then() }
                    .show()
            } else {
                promptPick(activity, onPick = { settle() }, then = { settle(); then() })
            }
        }
    }

    /**
     * Explains that a backup can be chosen by hand, then opens the picker. [onPick] runs when
     * the user chooses to pick; [then] runs when the prompt is skipped or the pick is over.
     */
    fun promptPick(activity: AppCompatActivity, onPick: () -> Unit = {}, then: () -> Unit = {}) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.backup_pick_prompt_title)
            .setMessage(R.string.backup_pick_prompt_message)
            .setCancelable(false)
            .setPositiveButton(R.string.backup_pick_prompt_pick) { _, _ ->
                onPick()
                pickAndRestore(activity, then)
            }
            .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ -> then() }
            .show()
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
