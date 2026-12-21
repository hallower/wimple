package kr.blogspot.charlie0301.wimple

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.CheckBoxPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.Preference.OnPreferenceChangeListener
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.impl.BankNotifications
import kr.blogspot.charlie0301.wimple.impl.ClassificationBackupManager
import kr.blogspot.charlie0301.wimple.impl.LocalReviewGates
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability

/**
 * "은행 알림 자동 분류 입력" sub-screen of the host settings two-pane layout. Owns the local
 * review toggle:
 *  - Usable on every device (issue #26): on-device Gemini Nano where available, otherwise the
 *    rule engine over confirmed entries. Status is queried via [GenAiAvailability.refresh] in
 *    onResume; while the first check is in flight the toggle stays disabled ("checking…").
 *
 * Notification access permission is required (the system-level NotificationListenerService
 * is the upstream source). When the user toggles ON without it, we route them to grant via
 * the same dialog the forward-to-Whooing screen uses; the toggle stays off until access is
 * granted and the user re-enables.
 *
 * Local review is INDEPENDENT of forward-to-Whooing — either path can be on alone or together.
 * The dual-use warning fires only when forward is ALSO on (same notification recorded twice
 * via two paths).
 */
class LocalReviewSettingsFragment : PreferenceFragmentCompat() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.settings_local_review)
        findPreference<Preference>(BankNotificationListener.KEY_BANK_NOTI_ADD_APP)
            ?.setOnPreferenceClickListener {
                startActivity(Intent(context, BankAppPickerActivity::class.java))
                false
            }
        refreshBankAppEntries()
        wireBackupPreferences()
        findPreference<Preference>(KEY_SEND_LOG)?.setOnPreferenceClickListener {
            activity?.let { ClassificationLogSender.showOnDemand(it) }
            true
        }
    }

    // -------------------- Task 5: 분류 학습 데이터 백업/복원 --------------------

    private fun wireBackupPreferences() {
        findPreference<Preference>(KEY_BACKUP_NOW)?.setOnPreferenceClickListener {
            triggerBackupNow()
            true
        }
        findPreference<Preference>(KEY_BACKUP_RESTORE)?.setOnPreferenceClickListener {
            triggerBackupRestore()
            true
        }
        findPreference<CheckBoxPreference>(ClassificationBackupManager.KEY_BACKUP_ENABLED)
            ?.onPreferenceChangeListener = OnPreferenceChangeListener { _, newValue ->
                if (newValue as Boolean) {
                    // Turning the toggle on shouldn't make the user wait up to a day for the
                    // throttled periodic check to notice — back up right away so "저장 on시
                    // 주기적으로 저장" reads as "starts now", not "starts sometime later".
                    // Posted so it runs after the toggle's own value actually persists —
                    // ClassificationBackupManager.isEnabled() would otherwise still read the
                    // pre-change value inside this same listener callback.
                    Handler(Looper.getMainLooper()).post {
                        val ctx = context
                        if (ctx != null) {
                            lifecycleScope.launch {
                                ClassificationBackupManager.backupNow(ctx)
                                if (isAdded) refreshBackupSummary()
                            }
                        }
                    }
                }
                true
            }
    }

    private fun triggerBackupNow() {
        val ctx = context ?: return
        if (ClassificationBackupManager.storageSupport() != ClassificationBackupManager.StorageSupport.SUPPORTED) {
            Toast.makeText(ctx, R.string.bank_noti_backup_summary_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { ClassificationBackupManager.hasLearnedData(ctx) }
            if (!isAdded) return@launch
            if (!hasData) {
                Toast.makeText(ctx, R.string.bank_noti_backup_now_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val ok = ClassificationBackupManager.backupNow(ctx)
            if (!isAdded) return@launch
            Toast.makeText(
                ctx,
                if (ok) R.string.bank_noti_backup_now_success else R.string.bank_noti_backup_now_failed,
                Toast.LENGTH_SHORT
            ).show()
            refreshBackupSummary()
        }
    }

    private fun triggerBackupRestore() {
        val ctx = context ?: return
        if (ClassificationBackupManager.storageSupport() != ClassificationBackupManager.StorageSupport.SUPPORTED) {
            Toast.makeText(ctx, R.string.bank_noti_backup_summary_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val host = activity as? androidx.appcompat.app.AppCompatActivity
        if (host == null) {
            Toast.makeText(ctx, R.string.bank_noti_backup_restore_none_found, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            // Another account's file is not offered as "the backup"; the user may still pick
            // a file by hand (the restore itself checks the owner again).
            val uri = withContext(Dispatchers.IO) {
                ClassificationBackupManager.findExistingBackupUri(ctx)?.takeIf { found ->
                    val json = ClassificationBackupManager.readBackupJsonBlocking(ctx, found)
                    val owner = json?.let { ClassificationBackupManager.backupUserId(it) }
                    val me = ClassificationBackupManager.currentUserId()
                    json != null && BackupRestoreOffer.isBackupJson(json) &&
                        (owner == null || me == null || owner == me)
                }
            }
            if (!isAdded) return@launch
            if (uri == null) {
                // Not found by name (e.g. written by a previous install): explain, then let
                // the user pick it.
                BackupRestoreOffer.promptPick(host)
                return@launch
            }
            val timestamp = ClassificationBackupManager.lastBackupTimestamp(ctx)
            val whenText = timestamp?.let { formatBackupTimestamp(ctx, it) } ?: "-"
            AlertDialog.Builder(ctx)
                .setTitle(R.string.bank_noti_backup_restore_confirm_title)
                .setMessage(getString(R.string.bank_noti_backup_restore_confirm_message, whenText))
                .setPositiveButton(android.R.string.ok) { _, _ -> performRestore(ctx, uri) }
                .setNeutralButton(R.string.bank_noti_backup_restore_pick_other) { _, _ ->
                    BackupRestoreOffer.pickAndRestore(host)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun performRestore(ctx: Context, uri: android.net.Uri) {
        lifecycleScope.launch {
            val json = ClassificationBackupManager.readBackupJson(ctx, uri)
            val result = json?.let { ClassificationBackupManager.restore(ctx, it) }
            if (!isAdded) return@launch
            if (result == null) {
                Toast.makeText(ctx, R.string.bank_noti_backup_restore_failed, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(ctx, BackupRestoreOffer.restoreMessage(ctx, result), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshBackupSummary() {
        val ctx = context ?: return
        val pref = findPreference<Preference>(KEY_BACKUP_NOW) ?: return
        if (ClassificationBackupManager.storageSupport() != ClassificationBackupManager.StorageSupport.SUPPORTED) {
            // Nothing can be written on this Android version: say so on the toggle itself
            // rather than letting it promise a daily backup.
            findPreference<CheckBoxPreference>(ClassificationBackupManager.KEY_BACKUP_ENABLED)?.let {
                it.isEnabled = false
                it.summary = ctx.getString(R.string.bank_noti_backup_summary_unsupported)
            }
            pref.isEnabled = false
            pref.summary = ctx.getString(R.string.bank_noti_backup_summary_unsupported)
            return
        }
        // Respect the opt-in toggle rather than unconditionally re-enabling — the preference
        // framework's own dependency wiring already disables this when the toggle is off, but
        // setting isEnabled=true here unconditionally would fight that on every refresh.
        pref.isEnabled = ClassificationBackupManager.isEnabled(ctx)
        val timestamp = ClassificationBackupManager.lastBackupTimestamp(ctx)
        pref.summary = if (timestamp == null) {
            ctx.getString(R.string.bank_noti_backup_summary_never)
        } else {
            ctx.getString(R.string.bank_noti_backup_summary_last, formatBackupTimestamp(ctx, timestamp))
        }
    }

    private fun formatBackupTimestamp(ctx: Context, epochMs: Long): String =
        DateFormat.format("yyyy-MM-dd HH:mm", epochMs).toString()

    private fun refreshBankAppEntries() {
        val ctx = context ?: return
        val appsPref = findPreference<MultiSelectListPreference>(
            BankNotificationListener.KEY_BANK_NOTI_APPS) ?: return

        BankNotifications.migrateLegacyMonitoredApps(ctx)
        val installedApps = BankNotifications.pruneUninstalledApps(ctx)

        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val sortOrder = prefs.getString(BankNotificationListener.KEY_BANK_NOTI_SORT_ORDER, "added")
        val sorted = ArrayList<Pair<String, String>>(installedApps.size)
        when (sortOrder) {
            "name" -> {
                for ((pkg, label) in installedApps) sorted.add(label to pkg)
                sorted.sortBy { it.first.lowercase() }
            }
            else -> {
                for (i in installedApps.indices.reversed()) {
                    val (pkg, label) = installedApps[i]
                    sorted.add(label to pkg)
                }
            }
        }

        appsPref.entries = sorted.map { it.first }.toTypedArray()
        appsPref.entryValues = sorted.map { it.second }.toTypedArray()

        val monitored = prefs.getStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, emptySet()) ?: emptySet()
        if (appsPref.values != monitored) {
            appsPref.values = HashSet(monitored)
        }
        // Say how many apps are watched; with none, nothing will ever reach the review queue.
        appsPref.summary = if (monitored.isEmpty()) {
            ctx.getString(R.string.bank_noti_apps_summary_none)
        } else {
            ctx.getString(R.string.bank_noti_apps_summary_count, monitored.size)
        }

        appsPref.onPreferenceChangeListener = OnPreferenceChangeListener { _, newValue ->
            @Suppress("UNCHECKED_CAST")
            val newSelected = (newValue as? Set<String>) ?: return@OnPreferenceChangeListener true
            val oldSelected = prefs.getStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, emptySet()) ?: emptySet()
            appsPref.summary = if (newSelected.isEmpty()) {
                ctx.getString(R.string.bank_noti_apps_summary_none)
            } else {
                ctx.getString(R.string.bank_noti_apps_summary_count, newSelected.size)
            }
            val removed = oldSelected - newSelected
            if (removed.isEmpty()) return@OnPreferenceChangeListener true

            val updated = BankNotifications.getCustomApps(ctx).toMutableList()
            updated.removeAll(removed)
            BankNotifications.setCustomApps(ctx, updated)

            Handler(Looper.getMainLooper()).post { refreshBankAppEntries() }
            true
        }

        val sortPref = findPreference<ListPreference>(BankNotificationListener.KEY_BANK_NOTI_SORT_ORDER)
        if (sortPref != null && sortPref.onPreferenceChangeListener == null) {
            sortPref.onPreferenceChangeListener = OnPreferenceChangeListener { _, _ ->
                Handler(Looper.getMainLooper()).post { refreshBankAppEntries() }
                true
            }
        }
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference.key == BankNotificationListener.KEY_BANK_NOTI_APPS) {
            refreshBankAppEntries()
        }
        super.onDisplayPreferenceDialog(preference)
    }

    /** Follows a model download while this screen is in front: the summary changes with it. */
    private val statusListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == GenAiAvailability.KEY_CACHED_STATUS && isAdded) applyState()
        }

    override fun onPause() {
        context?.let {
            PreferenceManager.getDefaultSharedPreferences(it)
                .unregisterOnSharedPreferenceChangeListener(statusListener)
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        applyState()
        refreshBankAppEntries()
        refreshBackupSummary()
        context?.let {
            PreferenceManager.getDefaultSharedPreferences(it)
                .registerOnSharedPreferenceChangeListener(statusListener)
        }
        // Kick a fresh availability check on every entry — cheap binder call into AICore.
        // When it completes we re-apply state so DOWNLOADABLE / DOWNLOADING / AVAILABLE
        // resolve to the right summary even if the cached value was stale.
        val ctx = context ?: return
        GenAiAvailability.refresh(ctx) {
            // Fragment may have been detached before the callback; check before touching prefs UI.
            if (isAdded) applyState()
        }
        // After returning from system notification-access settings, the user may have just
        // granted permission. Drop the "requested" flag and (if granted) move on to the data-
        // handling notice they came for. Mirrors BankNotificationSettingsFragment.onResume.
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        // The flag is consumed whether or not access was granted: a refusal must not leave
        // it behind to start the enable flow unasked on a later visit, once the user grants
        // access for some other reason.
        if (LocalReviewGates.consumeAccessRequest(prefs, BankNotificationListener.isNotificationAccessGranted(ctx))) {
            val toggle = findPreference<CheckBoxPreference>(
                BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW)
            if (toggle != null && !toggle.isChecked) {
                advanceFromAccess(ctx, prefs, toggle)
            }
        }
        // After the initial bank-app picker launched from the AI-enable flow, navigate to the
        // review screen so the first-time tutorial fires immediately.
        if (prefs.getBoolean(BankNotificationListener.KEY_LOCAL_REVIEW_POST_PICKER_PENDING, false)) {
            prefs.edit().putBoolean(BankNotificationListener.KEY_LOCAL_REVIEW_POST_PICKER_PENDING, false).apply()
            startActivity(
                Intent(ctx, BankNotificationReviewActivity::class.java)
                    .putExtra(BankNotificationReviewActivity.EXTRA_SHOW_TUTORIAL, true)
            )
        }
    }

    /**
     * Single source of truth for the toggle state. Issue #26: the feature works on every
     * device — with on-device AI where available, otherwise from confirmed entries — so only
     * the brief UNKNOWN (checking) state disables it. The summary ends with the "이 기기" line.
     */
    private fun applyState() {
        val ctx = context ?: return
        val toggle = findPreference<CheckBoxPreference>(
            BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW) ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)

        val status = GenAiAvailability.check(ctx)
        if (status == GenAiAvailability.Status.UNKNOWN) {
            toggle.isEnabled = false
            toggle.summary = ctx.getString(R.string.bank_noti_local_review_checking_summary)
            return
        }
        toggle.isEnabled = true
        val parts = mutableListOf(
            ctx.getString(R.string.bank_noti_local_review_summary),
            LocalReviewDevice.line(ctx, status)
        )
        when (status) {
            GenAiAvailability.Status.DOWNLOADABLE ->
                parts.add(ctx.getString(R.string.bank_noti_local_review_downloadable_summary))
            GenAiAvailability.Status.DOWNLOADING ->
                parts.add(ctx.getString(R.string.bank_noti_local_review_downloading_summary))
            else -> Unit
        }
        // On, but the system grant was revoked (or never landed): nothing arrives, and the
        // toggle alone wouldn't say why.
        if (toggle.isChecked && !BankNotificationListener.isNotificationAccessGranted(ctx)) {
            parts.add(ctx.getString(R.string.bank_noti_local_review_no_access_summary))
        }
        toggle.summary = parts.joinToString("\n")
        wireToggleHandler(ctx, prefs, toggle)
    }

    private fun wireToggleHandler(
        ctx: android.content.Context,
        prefs: android.content.SharedPreferences,
        toggle: CheckBoxPreference
    ) {
        toggle.onPreferenceChangeListener = OnPreferenceChangeListener { _, newValue ->
            val turningOn = newValue as Boolean
            if (!turningOn) return@OnPreferenceChangeListener true

            if (!BankNotificationListener.isNotificationAccessGranted(ctx)) {
                showNotificationAccessGuideDialog(ctx)
                return@OnPreferenceChangeListener false
            }
            advanceFromAccess(ctx, prefs, toggle)
            // Defer the flip to dialog confirmations so cancelling leaves it off.
            false
        }
    }

    /**
     * Notification access is granted — proceed with the post-access onboarding chain. First-
     * time users see the on-device-AI data-handling notice; subsequent enables skip straight
     * to the dual-use warning (only when forward is ALSO on).
     */
    private fun advanceFromAccess(
        ctx: android.content.Context,
        prefs: android.content.SharedPreferences,
        toggle: CheckBoxPreference
    ) {
        val infoShown = prefs.getBoolean(
            BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW_INFO_SHOWN, false
        )
        if (!infoShown) {
            showFirstTimeNotice(ctx, prefs, toggle)
        } else {
            showDualUseWarningOrEnable(ctx, prefs, toggle)
        }
    }

    private fun showFirstTimeNotice(
        ctx: android.content.Context,
        prefs: android.content.SharedPreferences,
        toggle: CheckBoxPreference
    ) {
        AlertDialog.Builder(ctx)
            .setTitle(R.string.bank_noti_local_review_info_title)
            .setMessage(ctx.getString(R.string.bank_noti_local_review_info_message, LocalReviewDevice.line(ctx)))
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.edit()
                    .putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW_INFO_SHOWN, true)
                    .apply()
                showDualUseWarningOrEnable(ctx, prefs, toggle)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Show the dual-use warning iff the forward path is currently ON — that's the only state
     * where a single notification can produce two entries (outside.json forward + AI-confirmed
     * makeEntry). When forward is off, AI is the only writer and the warning would be noise,
     * so we skip straight to flipping the toggle.
     */
    private fun showDualUseWarningOrEnable(
        ctx: android.content.Context,
        prefs: android.content.SharedPreferences,
        toggle: CheckBoxPreference
    ) {
        val forwardOn = prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, false)
        if (!forwardOn) {
            toggle.isChecked = true
            GenAiAvailability.ensureModel(ctx.applicationContext)
            offerRestoreThenAppPicker(ctx, prefs)
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.bank_noti_local_review_dual_warning_title)
            .setMessage(R.string.bank_noti_local_review_dual_warning_message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                toggle.isChecked = true
                GenAiAvailability.ensureModel(ctx.applicationContext)
                offerRestoreThenAppPicker(ctx, prefs)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Nothing learned yet: offer the backup restore first, then the bank-app picker. */
    private fun offerRestoreThenAppPicker(ctx: Context, prefs: android.content.SharedPreferences) {
        val host = activity as? androidx.appcompat.app.AppCompatActivity
        if (host == null) {
            maybeShowAppPickerForAiEnable(ctx, prefs)
            return
        }
        BackupRestoreOffer.offerOnEnable(host) {
            if (isAdded) maybeShowAppPickerForAiEnable(ctx, prefs)
        }
    }

    /**
     * 외부입력(forward) 없이 AI 분류 베타만 처음 켤 때 금융앱 선택창을 띄운다.
     * KEY_BANK_NOTI_APPS가 이미 채워져 있으면 (외부입력 플로우를 먼저 거친 경우) 스킵한다.
     */
    private fun maybeShowAppPickerForAiEnable(ctx: Context, prefs: android.content.SharedPreferences) {
        val apps = prefs.getStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, emptySet()) ?: emptySet()
        if (apps.isNotEmpty()) return
        Toast.makeText(ctx, R.string.bank_noti_picker_opening, Toast.LENGTH_SHORT).show()
        prefs.edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_INITIAL_PICKER_DONE, true)
            .putBoolean(BankNotificationListener.KEY_LOCAL_REVIEW_POST_PICKER_PENDING, true)
            .apply()
        startActivity(
            Intent(ctx, BankAppPickerActivity::class.java)
                .putExtra(BankAppPickerActivity.EXTRA_FINANCE_FILTER, true)
        )
    }

    private fun showNotificationAccessGuideDialog(ctx: android.content.Context) {
        val appName = ctx.getString(R.string.app_name)
        AlertDialog.Builder(ctx)
            .setTitle(R.string.bank_noti_access_dialog_title)
            .setMessage(ctx.getString(R.string.bank_noti_access_dialog_message, appName))
            .setCancelable(false)
            .setPositiveButton(R.string.bank_noti_access_dialog_open) { _, _ ->
                openNotificationAccessSettings(ctx)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openNotificationAccessSettings(ctx: android.content.Context) {
        // Mark requested so onResume can resume the AI-enable flow once permission lands —
        // mirrors BankNotificationSettingsFragment.openNotificationAccessSettings.
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, true)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val componentName = ComponentName(ctx, BankNotificationListener::class.java)
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        componentName.flattenToString()
                    )
                startActivity(intent)
                return
            } catch (_: Exception) {
                // fall through to list screen
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            Toast.makeText(
                ctx,
                ctx.getString(R.string.bank_noti_access_toast_find_app, ctx.getString(R.string.app_name)),
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(ctx, R.string.bank_noti_access_settings_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val KEY_BACKUP_NOW = "pref_bankNotiBackupNow"
        private const val KEY_BACKUP_RESTORE = "pref_bankNotiBackupRestore"
        private const val KEY_SEND_LOG = "pref_bankNotiSendLog"
    }
}
