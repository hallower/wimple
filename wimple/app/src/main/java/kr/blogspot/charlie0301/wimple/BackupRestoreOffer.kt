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

    /**
     * The one name the file picker's answer is filed under. It has to be the same after the
     * screen is recreated: the answer is handed to whoever registers under this name again.
     */
    private const val PICK_REGISTRY_KEY = "backup_pick"

    /**
     * Set while the file picker is in front: what comes after the pick. The picker is
     * another app, and the screen that opened it may be recreated before the answer arrives.
     * The code waiting for the answer is gone then; this note is what the new screen reads.
     */
    private const val KEY_PICK_PENDING = "pref_backupPickPending"
    private const val PICK_PLAIN = "plain"
    private const val PICK_THEN_ENABLE_FLOW = "enable"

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
                promptPick(activity, onPick = { settle() }, then = { settle(); then() }, enableFlow = true)
            }
        }
    }

    /**
     * Call from the host screen's onCreate. When the screen was recreated while the file
     * picker was in front, takes the picker's answer over: restores the chosen file and, for
     * a pick that was a step of turning automatic entry on, goes on to the bank-app picker.
     */
    fun attach(activity: AppCompatActivity, savedInstanceState: android.os.Bundle?) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        val pending = prefs.getString(KEY_PICK_PENDING, null) ?: return
        if (savedInstanceState == null) {
            // A fresh start: the picker's answer can only come back to a restored screen.
            prefs.edit().remove(KEY_PICK_PENDING).apply()
            return
        }
        val next: () -> Unit = {
            if (pending == PICK_THEN_ENABLE_FLOW && !activity.isFinishing && !activity.isDestroyed) {
                LocalReviewSuggestion.openPickerIfNoApps(activity, prefs)
            }
        }
        var launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register(PICK_REGISTRY_KEY, OpenBackupDocument()) { uri ->
            launcher?.unregister()
            prefs.edit().remove(KEY_PICK_PENDING).apply()
            if (uri == null) next() else restoreFrom(activity, uri, next)
        }
    }

    /**
     * Explains that a backup can be chosen by hand, then opens the picker. [onPick] runs when
     * the user chooses to pick; [then] runs when the prompt is skipped or the pick is over.
     */
    fun promptPick(
        activity: AppCompatActivity,
        onPick: () -> Unit = {},
        then: () -> Unit = {},
        enableFlow: Boolean = false
    ) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.backup_pick_prompt_title)
            .setMessage(R.string.backup_pick_prompt_message)
            .setCancelable(false)
            .setPositiveButton(R.string.backup_pick_prompt_pick) { _, _ ->
                onPick()
                pickAndRestore(activity, enableFlow, then)
            }
            .setNegativeButton(R.string.backup_restore_prompt_skip) { _, _ -> then() }
            .show()
    }

    /**
     * Opens the system file picker at Documents/Wimple and restores the chosen file. [then]
     * runs afterwards whatever happened (cancelled, not a backup, restored).
     *
     * [enableFlow] marks a pick that is a step of turning automatic entry on. Should the
     * screen be recreated while the picker is in front, [then] is gone with it; [attach]
     * then restores the file and continues that flow itself.
     */
    fun pickAndRestore(activity: AppCompatActivity, enableFlow: Boolean = false, then: () -> Unit = {}) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        // Registered on the registry directly (not in onCreate) so it can be launched from a
        // dialog at any time; unregistered as soon as the result arrives.
        var launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register(PICK_REGISTRY_KEY, OpenBackupDocument()) { uri ->
            launcher?.unregister()
            prefs.edit().remove(KEY_PICK_PENDING).apply()
            if (uri == null) then() else restoreFrom(activity, uri, then)
        }
        try {
            prefs.edit()
                .putString(KEY_PICK_PENDING, if (enableFlow) PICK_THEN_ENABLE_FLOW else PICK_PLAIN)
                .apply()
            launcher.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
        } catch (_: Exception) {
            launcher.unregister()
            prefs.edit().remove(KEY_PICK_PENDING).apply()
            Toast.makeText(activity, R.string.backup_pick_no_picker, Toast.LENGTH_LONG).show()
            then()
        }
    }

    /**
     * Reads [uri] and restores it, telling the user what happened; [then] runs afterwards
     * whatever the outcome. A backup of another account is refused by the restore itself. A
     * backup written before the owner was recorded could be anybody's, so the user is asked
     * first whether it is theirs.
     */
    fun restoreFrom(activity: AppCompatActivity, uri: Uri, then: () -> Unit = {}) {
        val ctx = activity.applicationContext
        activity.lifecycleScope.launch {
            val json = ClassificationBackupManager.readBackupJson(ctx, uri)
            val refusal = when {
                json == null -> ctx.getString(R.string.bank_noti_backup_restore_failed)
                !isBackupJson(json) -> ctx.getString(R.string.backup_pick_not_a_backup)
                else -> null
            }
            if (json == null || refusal != null) {
                Toast.makeText(ctx, refusal, Toast.LENGTH_LONG).show()
                then()
                return@launch
            }
            val restore = {
                activity.lifecycleScope.launch {
                    val message = ClassificationBackupManager.restore(ctx, json)?.let { restoreMessage(ctx, it) }
                        ?: ctx.getString(R.string.bank_noti_backup_restore_failed)
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                    then()
                }
            }
            val ownerUnknown = ClassificationBackupManager.backupUserId(json) == null &&
                ClassificationBackupManager.currentUserId() != null
            if (!ownerUnknown) {
                restore()
                return@launch
            }
            if (activity.isFinishing || activity.isDestroyed) {
                // Nobody to ask: leave the data alone.
                then()
                return@launch
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.backup_restore_unknown_owner_title)
                .setMessage(R.string.backup_restore_unknown_owner_message)
                .setCancelable(false)
                .setPositiveButton(R.string.backup_restore_prompt_restore) { _, _ -> restore() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> then() }
                .show()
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
