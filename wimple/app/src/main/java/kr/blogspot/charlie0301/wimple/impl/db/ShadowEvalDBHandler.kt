package kr.blogspot.charlie0301.wimple.impl.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Issue #26 shadow mode: one row per notification the rule engine classified alongside the AI
 * engine, later resolved with what the user actually confirmed. Lives in `wimple_shadow.db`
 * next to the shadow merchant-mapping table (see [MerchantMappingDBHandler] with
 * [DB_NAME]); nothing here is read by the real classification path. Pulled from a debug
 * device and summarized by `tools/shadow_report.py`.
 */
class ShadowEvalDBHandler(context: Context) {

    /** Rule-engine prediction recorded at classification time. */
    data class Prediction(
        val itemId: String,
        val notiTime: Long,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val ruleKind: String?,
        val ruleMerchant: String?,
        val ruleAmount: Double?,
        val ruleName: String?,
        val ruleJson: String,
        val aiJson: String,
        val stagesJson: String,
        val shadowMappings: Int,
        val classifiedAt: Long,
        val durationMs: Long
    )

    /** What the user did with the notification. */
    data class Outcome(
        val verdict: String,
        val via: String,
        val kind: String? = null,
        val merchant: String? = null,
        val amount: Double? = null,
        val leftAccountId: String? = null,
        val rightAccountId: String? = null,
        val amountOk: Boolean? = null,
        val resolvedAt: Long = System.currentTimeMillis()
    )

    data class Row(val prediction: Prediction, val outcome: Outcome?)

    data class Stats(
        val total: Int,
        val resolved: Int,
        val byVerdict: Map<String, Int>,
        val amountChecked: Int,
        val amountOk: Int
    ) {
        private fun count(v: String) = byVerdict[v] ?: 0
        /** Rows resolved by a booking (everything but IGNORED). */
        val booked: Int get() = resolved - count(VERDICT_IGNORED)
        val hits: Int get() = count(VERDICT_HIT_READY) + count(VERDICT_HIT_AMBIGUOUS)
        val readyWrong: Int get() = count(VERDICT_WRONG_READY)
        val wrong: Int get() = count(VERDICT_WRONG) + readyWrong
    }

    private val helper = Helper(context.applicationContext)

    /** Insert or replace the prediction; a re-classification resets the outcome. */
    @Synchronized
    fun savePrediction(p: Prediction) {
        helper.writableDatabase.insertWithOnConflict(TABLE, null, ContentValues().apply {
            put(COL_ITEM_ID, p.itemId)
            put(COL_NOTI_TIME, p.notiTime)
            put(COL_PACKAGE, p.packageName)
            put(COL_APP_LABEL, p.appLabel)
            put(COL_TITLE, p.title)
            put(COL_TEXT, p.text)
            put(COL_RULE_KIND, p.ruleKind)
            put(COL_RULE_MERCHANT, p.ruleMerchant)
            put(COL_RULE_AMOUNT, p.ruleAmount)
            put(COL_RULE_NAME, p.ruleName)
            put(COL_RULE_JSON, p.ruleJson)
            put(COL_AI_JSON, p.aiJson)
            put(COL_STAGES_JSON, p.stagesJson)
            put(COL_SHADOW_MAPPINGS, p.shadowMappings)
            put(COL_CLASSIFIED_AT, p.classifiedAt)
            put(COL_DURATION_MS, p.durationMs)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Record the outcome for an unresolved row. Returns false when there is no row (shadow
     * was off when it was classified) or it was already resolved.
     */
    @Synchronized
    fun resolve(itemId: String, o: Outcome): Boolean =
        helper.writableDatabase.update(TABLE, ContentValues().apply {
            put(COL_VERDICT, o.verdict)
            put(COL_VIA, o.via)
            put(COL_CONFIRMED_KIND, o.kind)
            put(COL_CONFIRMED_MERCHANT, o.merchant)
            put(COL_CONFIRMED_AMOUNT, o.amount)
            put(COL_CONFIRMED_L, o.leftAccountId)
            put(COL_CONFIRMED_R, o.rightAccountId)
            put(COL_AMOUNT_OK, o.amountOk?.let { if (it) 1 else 0 })
            put(COL_RESOLVED_AT, o.resolvedAt)
        }, "$COL_ITEM_ID = ? AND $COL_VERDICT IS NULL", arrayOf(itemId)) > 0

    fun find(itemId: String): Row? =
        helper.readableDatabase.query(TABLE, null, "$COL_ITEM_ID = ?", arrayOf(itemId),
            null, null, null, "1").use { c -> if (c.moveToFirst()) toRow(c) else null }

    fun findAll(): List<Row> =
        helper.readableDatabase.query(TABLE, null, null, null, null, null, "$COL_NOTI_TIME ASC")
            .use { c -> generateSequence { if (c.moveToNext()) toRow(c) else null }.toList() }

    fun stats(): Stats {
        val rows = findAll()
        val resolved = rows.mapNotNull { it.outcome }
        val amountChecked = resolved.mapNotNull { it.amountOk }
        return Stats(
            total = rows.size,
            resolved = resolved.size,
            byVerdict = resolved.groupingBy { it.verdict }.eachCount(),
            amountChecked = amountChecked.size,
            amountOk = amountChecked.count { it }
        )
    }

    @Synchronized
    fun clear() {
        helper.writableDatabase.delete(TABLE, null, null)
    }

    private fun Cursor.str(col: String): String? =
        getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.dbl(col: String): Double? =
        getColumnIndexOrThrow(col).let { if (isNull(it)) null else getDouble(it) }
    private fun Cursor.lng(col: String): Long =
        getLong(getColumnIndexOrThrow(col))

    private fun toRow(c: Cursor): Row {
        val p = Prediction(
            itemId = c.str(COL_ITEM_ID).orEmpty(),
            notiTime = c.lng(COL_NOTI_TIME),
            packageName = c.str(COL_PACKAGE).orEmpty(),
            appLabel = c.str(COL_APP_LABEL).orEmpty(),
            title = c.str(COL_TITLE).orEmpty(),
            text = c.str(COL_TEXT).orEmpty(),
            ruleKind = c.str(COL_RULE_KIND),
            ruleMerchant = c.str(COL_RULE_MERCHANT),
            ruleAmount = c.dbl(COL_RULE_AMOUNT),
            ruleName = c.str(COL_RULE_NAME),
            ruleJson = c.str(COL_RULE_JSON).orEmpty(),
            aiJson = c.str(COL_AI_JSON).orEmpty(),
            stagesJson = c.str(COL_STAGES_JSON).orEmpty(),
            shadowMappings = c.lng(COL_SHADOW_MAPPINGS).toInt(),
            classifiedAt = c.lng(COL_CLASSIFIED_AT),
            durationMs = c.lng(COL_DURATION_MS)
        )
        val verdict = c.str(COL_VERDICT) ?: return Row(p, null)
        val amountOkIdx = c.getColumnIndexOrThrow(COL_AMOUNT_OK)
        return Row(p, Outcome(
            verdict = verdict,
            via = c.str(COL_VIA).orEmpty(),
            kind = c.str(COL_CONFIRMED_KIND),
            merchant = c.str(COL_CONFIRMED_MERCHANT),
            amount = c.dbl(COL_CONFIRMED_AMOUNT),
            leftAccountId = c.str(COL_CONFIRMED_L),
            rightAccountId = c.str(COL_CONFIRMED_R),
            amountOk = if (c.isNull(amountOkIdx)) null else c.getInt(amountOkIdx) == 1,
            resolvedAt = c.lng(COL_RESOLVED_AT)
        ))
    }

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(CREATE_TABLE)
        }

        // Shared file with the shadow MerchantMappingDBHandler — see its Helper.onOpen.
        override fun onOpen(db: SQLiteDatabase) {
            if (!db.isReadOnly) db.execSQL(CREATE_TABLE)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    companion object {
        const val DB_NAME = "wimple_shadow.db"
        private const val DB_VERSION = 1
        const val TABLE = "shadow_eval"

        /** Predicted READY with the accounts the user booked. */
        const val VERDICT_HIT_READY = "HIT_READY"
        /** Predicted AMBIGUOUS with the accounts the user booked. */
        const val VERDICT_HIT_AMBIGUOUS = "HIT_AMBIGUOUS"
        /** Predicted AMBIGUOUS with other accounts. */
        const val VERDICT_WRONG = "WRONG"
        /** Predicted READY with other accounts — the costly miss (bulk confirm books it). */
        const val VERDICT_WRONG_READY = "WRONG_READY"
        /** No full account pair predicted: the user had to enter it. */
        const val VERDICT_NO_MAPPING = "NO_MAPPING"
        /** Booked by merging the two legs of a transfer. */
        const val VERDICT_TRANSFER_PAIR = "TRANSFER_PAIR"
        /** Dismissed, deleted or dropped as a duplicate. */
        const val VERDICT_IGNORED = "IGNORED"

        const val COL_ITEM_ID = "item_id"
        const val COL_NOTI_TIME = "noti_time"
        const val COL_PACKAGE = "package"
        const val COL_APP_LABEL = "app_label"
        const val COL_TITLE = "title"
        const val COL_TEXT = "text"
        const val COL_RULE_KIND = "rule_kind"
        const val COL_RULE_MERCHANT = "rule_merchant"
        const val COL_RULE_AMOUNT = "rule_amount"
        const val COL_RULE_NAME = "rule_name"
        const val COL_RULE_JSON = "rule_json"
        const val COL_AI_JSON = "ai_json"
        const val COL_STAGES_JSON = "stages_json"
        const val COL_SHADOW_MAPPINGS = "shadow_mappings"
        const val COL_CLASSIFIED_AT = "classified_at"
        const val COL_DURATION_MS = "duration_ms"
        const val COL_VERDICT = "verdict"
        const val COL_VIA = "via"
        const val COL_CONFIRMED_KIND = "confirmed_kind"
        const val COL_CONFIRMED_MERCHANT = "confirmed_merchant"
        const val COL_CONFIRMED_AMOUNT = "confirmed_amount"
        const val COL_CONFIRMED_L = "confirmed_l"
        const val COL_CONFIRMED_R = "confirmed_r"
        const val COL_AMOUNT_OK = "amount_ok"
        const val COL_RESOLVED_AT = "resolved_at"

        private const val CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS $TABLE (
                $COL_ITEM_ID TEXT PRIMARY KEY,
                $COL_NOTI_TIME INTEGER NOT NULL,
                $COL_PACKAGE TEXT,
                $COL_APP_LABEL TEXT,
                $COL_TITLE TEXT,
                $COL_TEXT TEXT,
                $COL_RULE_KIND TEXT,
                $COL_RULE_MERCHANT TEXT,
                $COL_RULE_AMOUNT REAL,
                $COL_RULE_NAME TEXT,
                $COL_RULE_JSON TEXT,
                $COL_AI_JSON TEXT,
                $COL_STAGES_JSON TEXT,
                $COL_SHADOW_MAPPINGS INTEGER NOT NULL DEFAULT 0,
                $COL_CLASSIFIED_AT INTEGER NOT NULL DEFAULT 0,
                $COL_DURATION_MS INTEGER NOT NULL DEFAULT 0,
                $COL_VERDICT TEXT,
                $COL_VIA TEXT,
                $COL_CONFIRMED_KIND TEXT,
                $COL_CONFIRMED_MERCHANT TEXT,
                $COL_CONFIRMED_AMOUNT REAL,
                $COL_CONFIRMED_L TEXT,
                $COL_CONFIRMED_R TEXT,
                $COL_AMOUNT_OK INTEGER,
                $COL_RESOLVED_AT INTEGER NOT NULL DEFAULT 0
            )
        """
    }
}
