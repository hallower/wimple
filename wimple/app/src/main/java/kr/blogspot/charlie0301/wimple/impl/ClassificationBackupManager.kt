package kr.blogspot.charlie0301.wimple.impl

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import org.json.JSONArray
import org.json.JSONObject

/**
 * Backs up the learned merchant→account mappings ([MerchantMappingDBHandler]) to a JSON file
 * outside the app's own storage, and restores from it. The ledger itself is NOT backed up
 * here: Whooing's server already holds it.
 *
 * The confirmed few-shot examples ([ExtractionExampleDBHandler]) are NOT in the backup. They
 * hold the text of bank notifications (balances, parts of account numbers, names), and the
 * file is unencrypted, readable by file managers and sync apps, and outlives the app. They
 * were in it once: such a file still restores its mappings, its texts are ignored, and the
 * files this install wrote are rewritten without them ([scrubOwnBackups]).
 *
 * Storage: the public `Documents/Wimple/` MediaStore collection under a fixed display name.
 * Files an app creates there are implicitly readable/writable by that same app (by package
 * name) with no runtime permission on API 29+, and they persist across an uninstall — so a
 * fresh install can silently rediscover a prior backup via [findExistingBackupUri], which is
 * exactly what the first-run restore prompt (SplashScreenActivity) needs. Devices below API 29
 * (pre-scoped-storage) are reported as [StorageSupport.UNSUPPORTED_OS_VERSION] rather than
 * falling back to a legacy permission-gated path — negligible install base for a minSdk-26 app
 * in this era, and half-working storage code is worse than an honest "unavailable".
 */
object ClassificationBackupManager {

    private const val LOG_TAG = "ClassificationBackup"

    /** The name used before backups were kept per user; still read, no longer written. */
    const val BACKUP_DISPLAY_NAME = "wimple_classification_backup.json"
    private const val BACKUP_NAME_PREFIX = "wimple_classification_backup"
    private const val BACKUP_RELATIVE_PATH = "Documents/Wimple/"
    private const val BACKUP_MIME_TYPE = "application/json"
    private const val SCHEMA_VERSION = 1
    private const val KEY_USER_ID = "whooingUserId"
    // The ledger the mappings were learned in: account ids are numbered per ledger.
    private const val KEY_SECTION_ID = "whooingSectionId"

    /** The mappings of every ledger but the one in use, each with its ledger id. */
    private const val KEY_OTHER_LEDGERS = "otherLedgers"

    private const val KEY_LAST_BACKUP_CHECK = "pref_classificationBackupLastCheck"
    private const val BACKUP_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /** Explicit opt-in gate — saving (manual or periodic) never runs unless the user has
     *  turned this on in settings. Defaults off: no silent saving before the user asks for
     *  it. Restore is NOT gated by this — reading a backup back in is a one-off explicit
     *  action in its own right, on the settings screen or the first-install prompt. */
    const val KEY_BACKUP_ENABLED = "pref_classificationBackupEnabled"

    fun isEnabled(ctx: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(ctx).getBoolean(KEY_BACKUP_ENABLED, false)

    enum class StorageSupport { SUPPORTED, UNSUPPORTED_OS_VERSION }

    fun storageSupport(): StorageSupport =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) StorageSupport.SUPPORTED
        else StorageSupport.UNSUPPORTED_OS_VERSION

    // -------------------- export --------------------

    /** Explicit "지금 백업" trigger from settings. Always writes, regardless of the throttle —
     *  but still requires [isEnabled], since the button itself is dependency-disabled in the
     *  UI until the user opts in; this is the backend-side half of that same rule. */
    suspend fun backupNow(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        if (!isEnabled(ctx)) return@withContext false
        if (storageSupport() != StorageSupport.SUPPORTED) return@withContext false
        // Nothing learned yet: an empty file would only overwrite a real backup (the user
        // who logged out and back in, then turned the toggle on to reach "복원").
        if (!hasLearnedData(ctx)) return@withContext false
        val ok = writeBackup(ctx, buildBackupJson(ctx))
        if (ok) markBackedUpNow(ctx)
        ok
    }

    /** True when a ledger has a learned mapping: what a backup holds. Reads the databases: call off the UI thread. */
    fun hasLearnedData(ctx: Context): Boolean =
        MerchantMappingDBHandler(ctx).findAll().isNotEmpty() ||
            otherLedgerStores(ctx).values.any { MerchantMappingDBHandler(ctx, it).findAll().isNotEmpty() }

    /** The stores of the ledgers other than the one in use that hold a file, by ledger id. */
    private fun otherLedgerStores(ctx: Context): Map<String, String> {
        val working = MerchantMappingDBHandler.workingSection(ctx)
        val workingFile = MerchantMappingDBHandler.storeName(ctx)
        return MerchantMappingDBHandler.stores(ctx).filter { (section, file) ->
            section != working && file != workingFile && ctx.getDatabasePath(file).exists()
        }
    }

    private fun mappingsJson(mappings: List<MerchantMappingDBHandler.Mapping>) = JSONArray().apply {
        mappings.forEach { m ->
            put(JSONObject().apply {
                put("merchantNorm", m.merchantNorm)
                put("kind", m.kind)
                put("lAccountType", m.lAccountType)
                put("lAccountId", m.lAccountId)
                put("rAccountType", m.rAccountType)
                put("rAccountId", m.rAccountId)
                put("lastUsed", m.lastUsed)
                put("hitCount", m.hitCount)
            })
        }
    }

    private fun pairsJson(store: MerchantMappingDBHandler) = JSONArray().apply {
        store.pairHistory().forEach { p ->
            put(JSONObject().apply {
                put("merchantNorm", p.merchantNorm)
                put("lAccountId", p.lAccountId)
                put("rAccountId", p.rAccountId)
                put("lastUsed", p.lastUsed)
            })
        }
    }

    /** Writes [root]'s mappings and pairs into [store]: (written, already newer there). */
    private fun restoreMappings(store: MerchantMappingDBHandler, root: JSONObject): Pair<Int, Int> {
        var restored = 0
        var skipped = 0
        root.optJSONArray("merchantMappings")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching {
                    val o = arr.getJSONObject(i)
                    store.restore(
                        MerchantMappingDBHandler.Mapping(
                            merchantNorm = o.getString("merchantNorm"),
                            kind = o.getString("kind"),
                            lAccountType = o.getString("lAccountType"),
                            lAccountId = o.getString("lAccountId"),
                            rAccountType = o.getString("rAccountType"),
                            rAccountId = o.getString("rAccountId"),
                            lastUsed = o.optLong("lastUsed", 0L),
                            hitCount = o.optInt("hitCount", 1)
                        )
                    )
                }.onSuccess { written -> if (written) restored++ else skipped++ }
            }
        }
        root.optJSONArray("merchantPairs")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching {
                    val o = arr.getJSONObject(i)
                    store.restorePair(
                        MerchantMappingDBHandler.PairRow(
                            merchantNorm = o.getString("merchantNorm"),
                            lAccountId = o.getString("lAccountId"),
                            rAccountId = o.getString("rAccountId"),
                            lastUsed = o.optLong("lastUsed", 0L)
                        )
                    )
                }
            }
        }
        return restored to skipped
    }

    /**
     * Opportunistic periodic backup: call from a low-frequency app-open hook. No-ops unless
     * the user has opted in ([isEnabled]), more than [BACKUP_CHECK_INTERVAL_MS] has passed
     * since the last check, AND there's learned data to save, so a fresh/empty install
     * doesn't write an empty file every day.
     */
    suspend fun backupIfDue(ctx: Context) {
        scrubOwnBackups(ctx)
        if (!isEnabled(ctx)) return
        if (storageSupport() != StorageSupport.SUPPORTED) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val last = prefs.getLong(KEY_LAST_BACKUP_CHECK, 0L)
        if (System.currentTimeMillis() - last < BACKUP_CHECK_INTERVAL_MS) return
        withContext(Dispatchers.IO) {
            if (hasLearnedData(ctx)) {
                if (writeBackup(ctx, buildBackupJson(ctx))) markBackedUpNow(ctx)
            } else {
                markBackedUpNow(ctx)
            }
        }
    }

    /**
     * Writes the backup before the learned data is wiped, if backups are on. Runs on the
     * caller's thread (the logout click): one small file, written before the user id goes.
     */
    fun backupBeforeWipe(ctx: Context): Boolean {
        if (!isEnabled(ctx)) return false
        if (storageSupport() != StorageSupport.SUPPORTED) return false
        if (!hasLearnedData(ctx)) return false
        return writeBackup(ctx, buildBackupJson(ctx))
    }

    private const val KEY_SCRUBBED = "pref_classificationBackupScrubbed"

    /**
     * [json] without the notification texts an earlier version wrote into backups, or null
     * when it holds none (or is not a backup at all).
     */
    @VisibleForTesting
    internal fun withoutNotificationTexts(json: String): String? = runCatching {
        val root = JSONObject(json)
        if (!root.has("extractionExamples")) null
        else root.apply { remove("extractionExamples") }.toString()
    }.getOrNull()

    /**
     * Once per install: rewrites the backup files this install wrote, whoever's they are and
     * whether backups are on or not, without their notification texts. Files of an earlier
     * install are out of reach (MediaStore lists only our own).
     */
    private suspend fun scrubOwnBackups(ctx: Context) {
        if (storageSupport() != StorageSupport.SUPPORTED) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (prefs.getBoolean(KEY_SCRUBBED, false)) return
        withContext(Dispatchers.IO) {
            var failed = false
            for (file in listOwnBackupFiles(ctx)) {
                val cleaned = readBackupJsonBlocking(ctx, file.uri)?.let { withoutNotificationTexts(it) } ?: continue
                try {
                    ctx.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(cleaned.toByteArray(Charsets.UTF_8)) }
                        ?: run { failed = true }
                } catch (t: Throwable) {
                    Log.w(LOG_TAG, "backup scrub failed", t)
                    failed = true
                }
            }
            if (!failed) prefs.edit().putBoolean(KEY_SCRUBBED, true).apply()
        }
    }

    private fun markBackedUpNow(ctx: Context) {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putLong(KEY_LAST_BACKUP_CHECK, System.currentTimeMillis())
            .apply()
    }

    /** The Whooing user the learned data belongs to; a backup is only restored for the same user. */
    @VisibleForTesting
    internal var currentUserId: () -> String? = { WimpleImpl.getInstance()?.userID?.takeIf { it.isNotBlank() } }

    /** The user id a backup was written for, or null for backups from before it was recorded. */
    fun backupUserId(json: String): String? =
        runCatching { JSONObject(json).optString(KEY_USER_ID, "").takeIf { it.isNotBlank() } }.getOrNull()

    @VisibleForTesting
    internal fun buildBackupJson(ctx: Context): String {
        val mappings = MerchantMappingDBHandler(ctx).findAll()
        return JSONObject().apply {
            put("version", SCHEMA_VERSION)
            put("exportedAt", System.currentTimeMillis())
            currentUserId()?.let { put(KEY_USER_ID, it) }
            MerchantMappingDBHandler.workingSection(ctx).takeIf { it.isNotBlank() }
                ?.let { put(KEY_SECTION_ID, it) }
            put("merchantMappings", mappingsJson(mappings))
            // Issue #26 stage 4: the pair history behind the rule engine's spread check, so
            // a restored device filters the same keys as the one the backup came from.
            put("merchantPairs", pairsJson(MerchantMappingDBHandler(ctx)))
            // The other ledgers' mappings: only the one in use was saved, and a reinstall
            // lost what had been learned in every other ledger.
            put(KEY_OTHER_LEDGERS, JSONArray().apply {
                otherLedgerStores(ctx).forEach { (section, file) ->
                    val store = MerchantMappingDBHandler(ctx, file)
                    put(JSONObject().apply {
                        put(KEY_SECTION_ID, section)
                        put("merchantMappings", mappingsJson(store.findAll()))
                        put("merchantPairs", pairsJson(store))
                    })
                }
            })
        }.toString()
    }

    /**
     * The file name for one user's backup. Learned data belongs to one Whooing account, so
     * each account on an install gets its own file; the next account's backup then never
     * overwrites the previous one. Null (not logged in) maps to the legacy shared name.
     */
    internal fun backupDisplayName(userId: String?): String =
        if (userId == null) BACKUP_DISPLAY_NAME
        else "${BACKUP_NAME_PREFIX}_${userId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json"

    /** True for the legacy shared name and MediaStore's "name (1).json" variants of it. */
    private fun isLegacyName(name: String): Boolean {
        val rest = name.removePrefix(BACKUP_NAME_PREFIX)
        return name.startsWith(BACKUP_NAME_PREFIX) && (rest.startsWith(".") || rest.startsWith(" ("))
    }

    private fun isNameFor(name: String, userId: String): Boolean {
        val stem = backupDisplayName(userId).removeSuffix(".json")
        val rest = name.removePrefix(stem)
        return name.startsWith(stem) && (rest.startsWith(".") || rest.startsWith(" ("))
    }

    private data class OwnFile(val uri: Uri, val name: String)

    /** Backup files this install owns in Documents/Wimple, newest first. */
    private fun listOwnBackupFiles(ctx: Context): List<OwnFile> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        return try {
            val collection = MediaStore.Files.getContentUri("external")
            ctx.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf("$BACKUP_NAME_PREFIX%.json", BACKUP_RELATIVE_PATH),
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                val out = ArrayList<OwnFile>()
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (c.moveToNext()) {
                    out.add(OwnFile(ContentUris.withAppendedId(collection, c.getLong(idCol)), c.getString(nameCol) ?: ""))
                }
                out
            } ?: emptyList()
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "backup lookup failed", t)
            emptyList()
        }
    }

    /**
     * Writes the current user's file; refuses when no user is logged in, since a backup
     * without an owner could be restored into any account. A legacy shared file of the same
     * user is deleted once the per-user file exists, so lookups don't keep finding a stale copy.
     */
    private fun writeBackup(ctx: Context, json: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val me = currentUserId() ?: return false
        return try {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Files.getContentUri("external")
            val own = listOwnBackupFiles(ctx)
            val uri = own.firstOrNull { isNameFor(it.name, me) }?.uri ?: resolver.insert(
                collection,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, backupDisplayName(me))
                    put(MediaStore.MediaColumns.MIME_TYPE, BACKUP_MIME_TYPE)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, BACKUP_RELATIVE_PATH)
                }
            ) ?: return false
            resolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            } ?: return false
            own.filter { isLegacyName(it.name) }.forEach { legacy ->
                val owner = readBackupJsonBlocking(ctx, legacy.uri)?.let { backupUserId(it) }
                if (owner == me) runCatching { resolver.delete(legacy.uri, null, null) }
            }
            true
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "backup write failed", t)
            false
        }
    }

    // -------------------- discovery + restore --------------------

    /**
     * Name lookup — no persisted URI/permission required. Without storage permission
     * MediaStore lists only files this install owns: a backup written by a previous install
     * (before an uninstall) is NOT found here; [kr.blogspot.charlie0301.wimple.BackupRestoreOffer]
     * lets the user pick it instead. The current user's own file comes first, then a legacy
     * shared file, then the newest file of any user (restore checks the owner).
     */
    fun findExistingBackupUri(ctx: Context): Uri? {
        val files = listOwnBackupFiles(ctx)
        if (files.isEmpty()) return null
        val me = currentUserId()
        val mine = me?.let { id -> files.firstOrNull { isNameFor(it.name, id) } }
        return (mine ?: files.firstOrNull { isLegacyName(it.name) } ?: files.first()).uri
    }

    fun hasExistingBackup(ctx: Context): Boolean = findExistingBackupUri(ctx) != null

    /** The file's change time ([modifiedSec], whole seconds) in millis. MediaStore has none (0)
     *  for a file created a moment ago: then the time of our own last write, null if unknown. */
    @VisibleForTesting
    internal fun backupTime(modifiedSec: Long, lastWriteMs: Long): Long? =
        if (modifiedSec > 0L) modifiedSec * 1000L else lastWriteMs.takeIf { it > 0L }

    /** Epoch-millis the backup file was last written, or null if none exists / lookup failed. */
    fun lastBackupTimestamp(ctx: Context): Long? {
        val uri = findExistingBackupUri(ctx) ?: return null
        return try {
            ctx.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED), null, null, null
            )?.use { c ->
                if (!c.moveToFirst()) null
                else backupTime(
                    c.getLong(0),
                    PreferenceManager.getDefaultSharedPreferences(ctx).getLong(KEY_LAST_BACKUP_CHECK, 0L)
                )
            }
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "backup timestamp lookup failed", t)
            null
        }
    }

    suspend fun readBackupJson(ctx: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        readBackupJsonBlocking(ctx, uri)
    }

    /** [readBackupJson] for callers already off the UI thread. */
    fun readBackupJsonBlocking(ctx: Context, uri: Uri): String? =
        try {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "backup read failed", t)
            null
        }

    /** Mappings a backup holds; 0 for a file with nothing to restore. */
    fun rowCount(json: String): Int = runCatching {
        val root = JSONObject(json)
        val others = root.optJSONArray(KEY_OTHER_LEDGERS)
        (root.optJSONArray("merchantMappings")?.length() ?: 0) +
            (0 until (others?.length() ?: 0)).sumOf {
                others!!.optJSONObject(it)?.optJSONArray("merchantMappings")?.length() ?: 0
            }
    }.getOrDefault(0)

    /**
     * [mappingsRestored] counts rows actually written; [mappingsSkipped] are rows the device
     * already had in a newer form. [otherUser] is set, with nothing restored, when the backup
     * was written for a different Whooing account.
     */
    data class RestoreResult(
        val mappingsRestored: Int,
        val mappingsSkipped: Int = 0,
        val otherUser: Boolean = false
    ) {
        val skipped: Int get() = mappingsSkipped
    }

    /**
     * Parses [json] and merges every mapping into its ledger's store via the `restore()`
     * writer (see that class for the merge-not-clobber rule). Malformed rows are skipped
     * individually rather than aborting the whole restore. Notification texts in a file of
     * an earlier version are not read.
     */
    suspend fun restore(ctx: Context, json: String): RestoreResult? = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(json)
            // Another account's learned data (and its notification texts) must not be merged
            // into this user's stores; a backup without a user id predates the check.
            val owner = root.optString(KEY_USER_ID, "").takeIf { it.isNotBlank() }
            val me = currentUserId()
            if (owner != null && me != null && owner != me) {
                return@withContext RestoreResult(0, otherUser = true)
            }
            // The mappings go back to the ledger they were learned in, whichever is open now;
            // a backup from before the ledger was recorded goes to the one in use.
            val section = root.optString(KEY_SECTION_ID, "").takeIf { it.isNotBlank() }
            val mappingHandler =
                if (section == null) MerchantMappingDBHandler(ctx)
                else MerchantMappingDBHandler(ctx, MerchantMappingDBHandler.storeName(ctx, section))

            var (mappingsRestored, mappingsSkipped) = restoreMappings(mappingHandler, root)
            root.optJSONArray(KEY_OTHER_LEDGERS)?.let { ledgers ->
                for (i in 0 until ledgers.length()) {
                    val ledger = ledgers.optJSONObject(i) ?: continue
                    val other = ledger.optString(KEY_SECTION_ID, "").takeIf { it.isNotBlank() } ?: continue
                    // Never into the ledger the top-level rows already went to.
                    if (other == section) continue
                    val (written, newer) = restoreMappings(
                        MerchantMappingDBHandler(ctx, MerchantMappingDBHandler.storeName(ctx, other)), ledger)
                    mappingsRestored += written
                    mappingsSkipped += newer
                }
            }

            RestoreResult(mappingsRestored, mappingsSkipped)
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "restore failed", t)
            null
        }
    }

    suspend fun deleteBackup(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        val uri = findExistingBackupUri(ctx) ?: return@withContext false
        try {
            ctx.contentResolver.delete(uri, null, null) > 0
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "backup delete failed", t)
            false
        }
    }
}
