package kr.blogspot.charlie0301.wimple.impl.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.Normalizer
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl

/**
 * Persisted "this notification merchant maps to these accounts" decisions, used by the local
 * review queue to skip the AI similarity step on the second-and-later occurrences of a known
 * merchant. Lives in its own SQLite file (`wimple_review.db`) rather than the existing
 * `wimple.db` because the [DatabaseHandler] singleton pattern there is single-table-per-
 * handler and bumping its DB_VERSION drops only the first registered table — keeping the
 * mapping store independent avoids that footgun.
 *
 * Primary key is (merchant_norm, kind). [normalize] strips whitespace and lowercases so
 * "GS25 강남점" and "gs25  강남점" collide. `kind` is included in the key because a refund
 * notification at the same merchant flips the left/right account choice; sharing one row
 * for both directions would force one to win and silently overwrite the other.
 *
 * `INSERT OR REPLACE` would reset hit_count, so [upsert] does an UPDATE-then-INSERT inside a
 * transaction. SQLite's `INSERT ... ON CONFLICT DO UPDATE` is API 28+ only and minSdk is 26.
 */
class MerchantMappingDBHandler(context: Context, dbName: String = storeName(context)) {

    data class Mapping(
        val merchantNorm: String,
        val kind: String,
        val lAccountType: String,
        val lAccountId: String,
        val rAccountType: String,
        val rAccountId: String,
        val lastUsed: Long,
        val hitCount: Int
    )

    // dbName: by default the store of the working ledger, see [storeName]. Issue #26 shadow
    // mode keeps its own mapping table in ShadowEvalDBHandler.DB_NAME so rule-engine learning
    // on an AI phone never touches the real mappings.
    // One open database per file for the whole app. Every `XxxDBHandler(ctx)` used to open
    // a connection of its own and never close it: dozens of them over a session, and writes
    // from separate connections that could find the file locked by each other.
    private val helper = sharedHelper(context.applicationContext, dbName)

    /**
     * Insert a new mapping or, if (merchantNorm, kind) already exists, overwrite the account
     * fields and bump hit_count + last_used. The increment is what makes "auto-learn the
     * correction" cleanly re-target an existing entry instead of leaving stale data behind.
     */
    @Synchronized
    fun upsert(
        merchantNorm: String,
        kind: String,
        lAccountType: String,
        lAccountId: String,
        rAccountType: String,
        rAccountId: String,
        now: Long = System.currentTimeMillis()
    ) {
        val key = normalize(merchantNorm)
        if (key.isBlank() || kind.isBlank()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val previous = find(key, kind)
            val updated = db.update(
                TABLE_NAME,
                ContentValues().apply {
                    put(COL_L_TYPE, lAccountType)
                    put(COL_L_ID, lAccountId)
                    put(COL_R_TYPE, rAccountType)
                    put(COL_R_ID, rAccountId)
                    put(COL_LAST_USED, now)
                },
                "$COL_MERCHANT_NORM = ? AND $COL_KIND = ?",
                arrayOf(key, kind)
            )
            if (updated > 0) {
                // hit_count counts confirmations of the CURRENT account pair: a re-confirmation
                // with different accounts starts over at 1 (issue #26 — the rule engine only
                // offers READY after repeated confirmations of the same pair). Compare against
                // the pre-update row so the check sees the old accounts.
                val sameAccounts = previous == null || (previous.lAccountType == lAccountType &&
                    previous.lAccountId == lAccountId && previous.rAccountType == rAccountType &&
                    previous.rAccountId == rAccountId)
                db.execSQL(
                    "UPDATE $TABLE_NAME SET $COL_HIT_COUNT = " +
                        (if (sameAccounts) "$COL_HIT_COUNT + 1" else "1") +
                        " WHERE $COL_MERCHANT_NORM = ? AND $COL_KIND = ?",
                    arrayOf(key, kind)
                )
            } else {
                db.insert(TABLE_NAME, null, ContentValues().apply {
                    put(COL_MERCHANT_NORM, key)
                    put(COL_KIND, kind)
                    put(COL_L_TYPE, lAccountType)
                    put(COL_L_ID, lAccountId)
                    put(COL_R_TYPE, rAccountType)
                    put(COL_R_ID, rAccountId)
                    put(COL_LAST_USED, now)
                    put(COL_HIT_COUNT, 1)
                })
            }
            // Issue #26 stage 4: every account pair this merchant was booked with (and when),
            // so the rule engine can tell a real merchant from a counterparty spread over
            // many pairs. REPLACE refreshes last_used for a pair seen again.
            db.insertWithOnConflict(PAIR_TABLE_NAME, null, ContentValues().apply {
                put(COL_MERCHANT_NORM, key)
                put(COL_L_ID, lAccountId)
                put(COL_R_ID, rAccountId)
                put(COL_LAST_USED, now)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Distinct account pairs [merchantNorm] was confirmed with (any kind) within the last
     * [PAIR_WINDOW_MS]. Used by the rule engine only. The window keeps an old correction or
     * a card changed years ago from disqualifying a merchant for good.
     */
    fun distinctPairCount(merchantNorm: String, now: Long = System.currentTimeMillis()): Int {
        val key = normalize(merchantNorm)
        if (key.isBlank()) return 0
        helper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $PAIR_TABLE_NAME WHERE $COL_MERCHANT_NORM = ? AND $COL_LAST_USED >= ?",
            arrayOf(key, (now - PAIR_WINDOW_MS).toString())
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    data class PairRow(val merchantNorm: String, val lAccountId: String, val rAccountId: String, val lastUsed: Long)

    /** Every pair-history row, for the backup. */
    fun pairHistory(): List<PairRow> {
        val out = ArrayList<PairRow>()
        helper.readableDatabase.query(PAIR_TABLE_NAME, null, null, null, null, null, null).use { c ->
            while (c.moveToNext()) out.add(
                PairRow(
                    c.getString(c.getColumnIndexOrThrow(COL_MERCHANT_NORM)),
                    c.getString(c.getColumnIndexOrThrow(COL_L_ID)),
                    c.getString(c.getColumnIndexOrThrow(COL_R_ID)),
                    c.getLong(c.getColumnIndexOrThrow(COL_LAST_USED))
                )
            )
        }
        return out
    }

    /** Restore-only write for the pair history: keeps the newer last_used of local and backup. */
    @Synchronized
    fun restorePair(row: PairRow) {
        val key = normalize(row.merchantNorm)
        if (key.isBlank() || row.lAccountId.isBlank() || row.rAccountId.isBlank()) return
        val db = helper.writableDatabase
        db.insertWithOnConflict(PAIR_TABLE_NAME, null, ContentValues().apply {
            put(COL_MERCHANT_NORM, key)
            put(COL_L_ID, row.lAccountId)
            put(COL_R_ID, row.rAccountId)
            put(COL_LAST_USED, row.lastUsed)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        db.execSQL(
            "UPDATE $PAIR_TABLE_NAME SET $COL_LAST_USED = ? WHERE $COL_MERCHANT_NORM = ? AND $COL_L_ID = ? AND $COL_R_ID = ? AND $COL_LAST_USED < ?",
            arrayOf(row.lastUsed, key, row.lAccountId, row.rAccountId, row.lastUsed)
        )
    }

    fun find(merchantNorm: String, kind: String): Mapping? {
        val key = normalize(merchantNorm)
        if (key.isBlank() || kind.isBlank()) return null
        helper.readableDatabase.query(
            TABLE_NAME, null,
            "$COL_MERCHANT_NORM = ? AND $COL_KIND = ?",
            arrayOf(key, kind),
            null, null, null, "1"
        ).use { c ->
            return if (c.moveToFirst()) cursorToMapping(c) else null
        }
    }

    /**
     * Restore-only write used by [kr.blogspot.charlie0301.wimple.impl.ClassificationBackupManager]:
     * writes every field exactly as given (including hit_count/last_used) via INSERT OR REPLACE,
     * unlike [upsert] which always bumps hit_count by 1. Merges rather than clobbers — the row
     * confirmed more recently (last_used) wins, so restoring an older backup can't erase newer
     * learning. hit_count is not the measure: a correction to other accounts restarts it at 1
     * (see [upsert]), so an old backup with a high count would otherwise undo the correction.
     */
    /** Returns true when the row was written; false when invalid or the local row is newer. */
    @Synchronized
    fun restore(mapping: Mapping): Boolean {
        val key = normalize(mapping.merchantNorm)
        if (key.isBlank() || mapping.kind.isBlank()) return false
        val existing = find(key, mapping.kind)
        if (existing != null && existing.lastUsed >= mapping.lastUsed) return false
        helper.writableDatabase.insertWithOnConflict(
            TABLE_NAME, null,
            ContentValues().apply {
                put(COL_MERCHANT_NORM, key)
                put(COL_KIND, mapping.kind)
                put(COL_L_TYPE, mapping.lAccountType)
                put(COL_L_ID, mapping.lAccountId)
                put(COL_R_TYPE, mapping.rAccountType)
                put(COL_R_ID, mapping.rAccountId)
                put(COL_LAST_USED, mapping.lastUsed)
                put(COL_HIT_COUNT, mapping.hitCount)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return true
    }

    fun findAll(): List<Mapping> {
        val out = ArrayList<Mapping>()
        helper.readableDatabase.query(
            TABLE_NAME, null, null, null, null, null,
            "$COL_LAST_USED DESC"
        ).use { c ->
            while (c.moveToNext()) out.add(cursorToMapping(c))
        }
        return out
    }

    @Synchronized
    fun delete(merchantNorm: String, kind: String): Boolean {
        val key = normalize(merchantNorm)
        if (key.isBlank() || kind.isBlank()) return false
        val db = helper.writableDatabase
        val removed = db.delete(
            TABLE_NAME,
            "$COL_MERCHANT_NORM = ? AND $COL_KIND = ?",
            arrayOf(key, kind)
        ) > 0
        // Once no mapping of any kind is left for the key, its pair history goes too, so a
        // key the cleanup dropped (or the user re-learns from scratch) starts clean.
        if (removed) {
            db.rawQuery("SELECT 1 FROM $TABLE_NAME WHERE $COL_MERCHANT_NORM = ? LIMIT 1", arrayOf(key)).use { c ->
                if (!c.moveToFirst()) db.delete(PAIR_TABLE_NAME, "$COL_MERCHANT_NORM = ?", arrayOf(key))
            }
        }
        return removed
    }

    @Synchronized
    fun clear() {
        helper.writableDatabase.delete(TABLE_NAME, null, null)
        helper.writableDatabase.delete(PAIR_TABLE_NAME, null, null)
    }

    /** Closes the file for every handler of it; only needed before it is deleted. */
    fun close() = synchronized(helpers) {
        helpers.entries.removeAll { (_, s) -> if (s.helper === helper) { s.helper.close(); true } else false }
    }

    private fun cursorToMapping(c: android.database.Cursor) = Mapping(
        merchantNorm = c.getString(c.getColumnIndexOrThrow(COL_MERCHANT_NORM)),
        kind = c.getString(c.getColumnIndexOrThrow(COL_KIND)),
        lAccountType = c.getString(c.getColumnIndexOrThrow(COL_L_TYPE)),
        lAccountId = c.getString(c.getColumnIndexOrThrow(COL_L_ID)),
        rAccountType = c.getString(c.getColumnIndexOrThrow(COL_R_TYPE)),
        rAccountId = c.getString(c.getColumnIndexOrThrow(COL_R_ID)),
        lastUsed = c.getLong(c.getColumnIndexOrThrow(COL_LAST_USED)),
        hitCount = c.getInt(c.getColumnIndexOrThrow(COL_HIT_COUNT))
    )

    private class Helper(ctx: Context, name: String) : SQLiteOpenHelper(ctx, name, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(CREATE_TABLE)
            db.execSQL(CREATE_PAIR_TABLE)
        }

        // The shadow DB file is shared with ShadowEvalDBHandler: whichever helper opens it
        // first runs onCreate, so each one also creates its own table on open.
        override fun onOpen(db: SQLiteDatabase) {
            if (!db.isReadOnly) {
                db.execSQL(CREATE_TABLE)
                // Added without a version bump: onUpgrade would drop the learned mappings.
                db.execSQL(CREATE_PAIR_TABLE)
                if (!hasColumn(db, PAIR_TABLE_NAME, COL_LAST_USED)) {
                    db.execSQL("ALTER TABLE $PAIR_TABLE_NAME ADD COLUMN $COL_LAST_USED INTEGER NOT NULL DEFAULT 0")
                    // Rows from before the column existed must not drop out of the 180-day
                    // window at once: date them from their mapping, or from now.
                    db.execSQL(
                        "UPDATE $PAIR_TABLE_NAME SET $COL_LAST_USED = COALESCE(" +
                            "(SELECT MAX(m.$COL_LAST_USED) FROM $TABLE_NAME m WHERE m.$COL_MERCHANT_NORM = $PAIR_TABLE_NAME.$COL_MERCHANT_NORM), ?)" +
                            " WHERE $COL_LAST_USED = 0",
                        arrayOf<Any>(System.currentTimeMillis())
                    )
                }
            }
        }

        private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                val nameIdx = c.getColumnIndexOrThrow("name")
                while (c.moveToNext()) if (c.getString(nameIdx) == column) return true
                false
            }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_NAME")
            db.execSQL("DROP TABLE IF EXISTS $PAIR_TABLE_NAME")
            onCreate(db)
        }
    }

    companion object {
        private const val DB_NAME = "wimple_review.db"
        private const val DB_VERSION = 1

        // One helper per file name, with the full path it was opened at. The app has one
        // data folder; a test has a fresh one, and its helper then replaces the last test's
        // (kept, the last test's whole app would stay in memory with it).
        private class Shared(val path: String, val helper: Helper)
        private val helpers = HashMap<String, Shared>()

        private fun sharedHelper(ctx: Context, name: String): Helper = synchronized(helpers) {
            val path = ctx.getDatabasePath(name).absolutePath
            helpers[name]?.let { if (it.path == path) return it.helper else it.helper.close() }
            Helper(ctx, name).also { helpers[name] = Shared(path, it) }
        }

        // ---- one store per ledger ----
        //
        // A mapping says "this merchant goes to these two accounts", and names the accounts
        // by id. Ids are numbered per ledger (x1, x2, ... in each), so a mapping learned in
        // one ledger points at some other account in the next: after a switch of ledger a
        // known merchant was offered, one tap from booked, with the wrong accounts. Each
        // ledger therefore has a file of its own, and a switch back finds its mappings again.
        private const val SCOPE_PREFS = "wimple.learning.scope"
        private const val KEY_STORE_PREFIX = "store_"
        private const val SECTION_DB_PREFIX = "wimple_review_s_"
        private val scopeLock = Any()

        /** The ledger in use: the session in memory, or what it stored (a process no screen started). */
        @JvmStatic
        fun workingSection(ctx: Context): String {
            val live = runCatching { WimpleImpl.getInstance()?.defaultSectionID }.getOrNull()
            if (!live.isNullOrBlank()) return live
            return ctx.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
                .getString("section_id", "") ?: ""
        }

        /**
         * The file holding the mappings of [section] (the working ledger by default). The
         * file from before stores were kept per ledger goes to the ledger in use when this
         * is first asked: that is where its mappings were learned. With no ledger chosen
         * yet it is that same file, which the first ledger then takes over.
         */
        @JvmStatic
        @JvmOverloads
        fun storeName(ctx: Context, section: String = workingSection(ctx)): String {
            if (section.isBlank()) return DB_NAME
            synchronized(scopeLock) {
                val prefs = ctx.applicationContext.getSharedPreferences(SCOPE_PREFS, Context.MODE_PRIVATE)
                prefs.getString(KEY_STORE_PREFIX + section, null)?.let { return it }
                val editor = prefs.edit()
                var name = sectionFile(section)
                val legacyTaken = prefs.all.any { it.key.startsWith(KEY_STORE_PREFIX) && it.value == DB_NAME }
                if (!legacyTaken) {
                    val owner = workingSection(ctx).ifBlank { section }
                    editor.putString(KEY_STORE_PREFIX + owner, DB_NAME)
                    if (owner == section) name = DB_NAME
                }
                editor.putString(KEY_STORE_PREFIX + section, name).apply()
                return name
            }
        }

        // Hex of the id: a file name must not depend on what characters an id may hold.
        private fun sectionFile(section: String): String =
            SECTION_DB_PREFIX + section.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) } + ".db"

        /** Every ledger that has a store, with its file. */
        @JvmStatic
        fun stores(ctx: Context): Map<String, String> = synchronized(scopeLock) {
            ctx.applicationContext.getSharedPreferences(SCOPE_PREFS, Context.MODE_PRIVATE).all
                .filter { it.key.startsWith(KEY_STORE_PREFIX) && it.value is String }
                .map { it.key.removePrefix(KEY_STORE_PREFIX) to it.value as String }
                .toMap()
        }

        /** Logout: the mappings of every ledger go, and the files of all but the first. */
        @JvmStatic
        fun clearAll(ctx: Context) {
            val app = ctx.applicationContext
            synchronized(scopeLock) {
                val files = stores(app).values.toMutableSet().apply { add(DB_NAME) }
                for (file in files) {
                    if (file != DB_NAME && !app.getDatabasePath(file).exists()) continue
                    val store = MerchantMappingDBHandler(app, file)
                    store.clear()
                    if (file != DB_NAME) {
                        store.close()
                        app.deleteDatabase(file)
                    }
                }
                app.getSharedPreferences(SCOPE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            }
        }

        const val TABLE_NAME = "merchant_mapping"
        const val PAIR_TABLE_NAME = "merchant_pair_history"
        /** Pairs older than this no longer count toward the spread check. */
        const val PAIR_WINDOW_MS = 180L * 24 * 3600 * 1000

        const val COL_MERCHANT_NORM = "merchant_norm"
        const val COL_KIND = "kind"
        const val COL_L_TYPE = "l_account_type"
        const val COL_L_ID = "l_account_id"
        const val COL_R_TYPE = "r_account_type"
        const val COL_R_ID = "r_account_id"
        const val COL_LAST_USED = "last_used"
        const val COL_HIT_COUNT = "hit_count"

        private const val CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                $COL_MERCHANT_NORM TEXT NOT NULL,
                $COL_KIND TEXT NOT NULL,
                $COL_L_TYPE TEXT NOT NULL,
                $COL_L_ID TEXT NOT NULL,
                $COL_R_TYPE TEXT NOT NULL,
                $COL_R_ID TEXT NOT NULL,
                $COL_LAST_USED INTEGER NOT NULL DEFAULT 0,
                $COL_HIT_COUNT INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY ($COL_MERCHANT_NORM, $COL_KIND)
            )
        """

        private const val CREATE_PAIR_TABLE = """
            CREATE TABLE IF NOT EXISTS $PAIR_TABLE_NAME (
                $COL_MERCHANT_NORM TEXT NOT NULL,
                $COL_L_ID TEXT NOT NULL,
                $COL_R_ID TEXT NOT NULL,
                $COL_LAST_USED INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY ($COL_MERCHANT_NORM, $COL_L_ID, $COL_R_ID)
            )
        """

        /**
         * Collapse superficial encoding/format variants of the same merchant string into a
         * single key, while keeping genuinely-different stores distinct. Each step is layered
         * on the prior so a merchant typed with a fullwidth IME, copy-pasted with stray BOM,
         * or wrapped in a bracket ends up at the same key as the canonical form:
         *
         * 1. NFKC unifies fullwidth/halfwidth and compatibility forms (ＧＳ２５ → GS25,
         *    ① → 1) and composed/decomposed Korean — these are encoding artifacts the user
         *    never sees, but they would otherwise produce phantom-distinct rows.
         * 2. Zero-width chars (BOM, ZWSP, ZWNJ, ZWJ) sometimes ride along on copy-paste from
         *    web-rendered notifications and would create invisible-but-distinct keys.
         * 3. Brackets become spaces — keeps the content inside (so "GS25(강남점)" and
         *    "GS25(역삼점)" stay distinct after collapse) while letting "GS25(강남점)" and
         *    "GS25 강남점" collide once whitespace is collapsed below.
         * 4. Leading/trailing punctuation+space is trimmed so "·이마트" and "이마트 " collide
         *    on "이마트". Interior punctuation (`이마트.com`, `4·19기념관`) survives by design.
         * 5. Existing baseline: collapse interior whitespace runs, lowercase.
         *
         * Does NOT strip the corporate marker `(주)` or store-suffixes like `점/매장/지점`
         * — that would merge actually-different stores; see #2-B in the design doc.
         */
        fun normalize(raw: String): String {
            if (raw.isBlank()) return ""
            val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            val noZeroWidth = nfkc.replace(ZERO_WIDTH_REGEX, "")
            val bracketsAsSpaces = noZeroWidth.replace(BRACKET_REGEX, " ")
            val edgesTrimmed = bracketsAsSpaces.replace(EDGE_PUNCT_REGEX, "")
            return edgesTrimmed.replace(WHITESPACE_RUN_REGEX, " ").lowercase()
        }

        // ZWSP (U+200B), ZWNJ (U+200C), ZWJ (U+200D), BOM (U+FEFF) — the four invisibles
        // that ride along on copy-paste from web-rendered notifications. Listed via escapes
        // so the source stays grep-able rather than embedding the literal invisibles inline.
        private val ZERO_WIDTH_REGEX = Regex("[\\u200B\\u200C\\u200D\\uFEFF]")
        // ASCII + halfwidth + fullwidth bracket pairs. NFKC above already maps fullwidth
        // brackets to ASCII, but listing both is harmless and avoids depending on that
        // implementation detail across platforms.
        private val BRACKET_REGEX = Regex("[()\\[\\]{}\\uFF08\\uFF09\\uFF3B\\uFF3D\\uFF5B\\uFF5D]")
        // Use Unicode property \p{P} (all punctuation categories Pc/Pd/Pe/Pf/Pi/Po/Ps), not
        // POSIX \p{Punct} which is ASCII-only and would miss the Korean middle dot `·`,
        // CJK punctuation, fullwidth dashes, and similar.
        private val EDGE_PUNCT_REGEX = Regex("^[\\p{P}\\s]+|[\\p{P}\\s]+$")
        private val WHITESPACE_RUN_REGEX = Regex("\\s+")
    }
}
