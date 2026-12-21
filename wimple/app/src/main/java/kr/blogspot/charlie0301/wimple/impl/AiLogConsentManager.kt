package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Manages the opt-in dialog for emailing classification diagnostic logs (AI and the
 * confirmed-entry rule engine alike — issue #26).
 *
 * Gate (all must hold):
 *   - not opted out ("다시 묻지 않기"), not already shown in this app process
 *   - [INTERVAL_MS] (90 days) since the last prompt, [LONG_INTERVAL_MS] (180 days) after the
 *     user skipped [SKIP_STREAK_FOR_LONG_INTERVAL] prompts in a row
 *   - the feature has been in use for [MIN_USE_MS] (14 days, counted from the first review
 *     screen visit) and the log holds [MIN_COUNTED_ENTRIES] counted runs
 * Trigger (any one):
 *   (b) real failures in the most recent [RECENT_WINDOW_SIZE] counted runs are at least
 *       [FAILURE_MIN_COUNT] and [FAILURE_MIN_RATIO] of them
 *   (c) at least [DISMISSAL_THRESHOLD] review-row dismissals within 30 days
 * The old "log is full (90 entries)" trigger is gone: at ~10 notifications a day it fired
 * every month.
 *
 * Counted runs exclude prefilter skips (marketing / benefit notices). A real failure is ERROR
 * or an UNPARSED run that could not extract the amount / direction; the rule engine's
 * "no mapping" (a normal manual-entry row) is not a failure.
 *
 * Privacy:
 *   - Logs are sent only on explicit user consent.
 *   - The consent statement is embedded in the email body.
 *   - The email body states that logs will be deleted within 30 days of receipt.
 */
object AiLogConsentManager {

    private const val KEY_NEVER_ASK    = "pref_aiLogConsent_neverAsk"
    private const val KEY_LAST_SHOWN   = "pref_aiLogConsent_lastShownMs"
    private const val KEY_DISMISSALS   = "pref_aiLogConsent_dismissals"
    private const val KEY_SKIP_STREAK  = "pref_aiLogConsent_skipStreak"
    private const val KEY_FIRST_USE    = "pref_aiLogConsent_firstUseMs"

    private const val DAY_MS = 24L * 3600 * 1000
    internal const val INTERVAL_MS             = 90L * DAY_MS
    internal const val LONG_INTERVAL_MS        = 180L * DAY_MS
    internal const val SKIP_STREAK_FOR_LONG_INTERVAL = 2
    internal const val MIN_USE_MS              = 14L * DAY_MS
    internal const val MIN_COUNTED_ENTRIES     = 30
    internal const val RECENT_WINDOW_SIZE      = 50
    internal const val FAILURE_MIN_COUNT       = 15
    internal const val FAILURE_MIN_RATIO       = 0.3
    internal const val DISMISSAL_THRESHOLD     = 20
    private const val DISMISSAL_WINDOW_MS      = 30L * DAY_MS

    /** At most one prompt per app process. */
    @Volatile
    private var shownThisProcess = false

    // ---- Public API ---------------------------------------------------------

    /** Record a review-row dismissal. Call from btn_dismiss handler. */
    fun recordDismissal(ctx: Context, now: Long = System.currentTimeMillis()) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val cutoff = now - DISMISSAL_WINDOW_MS
        val raw = prefs.getString(KEY_DISMISSALS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }

        // Prune entries older than 30 days and append the new one
        val pruned = JSONArray()
        for (i in 0 until arr.length()) {
            val ts = arr.optLong(i, 0L)
            if (ts >= cutoff) pruned.put(ts)
        }
        pruned.put(now)
        prefs.edit().putString(KEY_DISMISSALS, pruned.toString()).apply()
    }

    /** Returns true if the consent dialog should be shown right now. */
    fun shouldPrompt(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)

        if (prefs.getBoolean(KEY_NEVER_ASK, false)) return false
        if (shownThisProcess) return false

        // The first call is the first review-screen visit: start the "in use" clock there.
        val firstUse = prefs.getLong(KEY_FIRST_USE, 0L)
        if (firstUse == 0L) {
            prefs.edit().putLong(KEY_FIRST_USE, now).apply()
            return false
        }
        if (now - firstUse < MIN_USE_MS) return false

        val lastShown = prefs.getLong(KEY_LAST_SHOWN, 0L)
        val interval = if (prefs.getInt(KEY_SKIP_STREAK, 0) >= SKIP_STREAK_FOR_LONG_INTERVAL)
            LONG_INTERVAL_MS else INTERVAL_MS
        if (lastShown > 0L && now - lastShown < interval) return false

        val counted = AiClassificationLog.getAll(ctx).filterNot { isPrefilterSkip(it) }
        if (counted.size < MIN_COUNTED_ENTRIES) return false

        // (b) Too many real failures in the recent window
        val recent = counted.takeLast(RECENT_WINDOW_SIZE)
        val failCount = recent.count { isFailure(it) }
        if (failCount >= FAILURE_MIN_COUNT && failCount >= recent.size * FAILURE_MIN_RATIO) return true

        // (c) Too many dismissals in the last 30 days
        val cutoff = now - DISMISSAL_WINDOW_MS
        val raw = prefs.getString(KEY_DISMISSALS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val dismissCount = (0 until arr.length()).count { arr.optLong(it, 0L) >= cutoff }
        if (dismissCount >= DISMISSAL_THRESHOLD) return true

        return false
    }

    /** The user chose "이번만 거절". Two in a row stretch the interval to 180 days. */
    fun recordSkip(ctx: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        prefs.edit().putInt(KEY_SKIP_STREAK, prefs.getInt(KEY_SKIP_STREAK, 0) + 1).apply()
    }

    /** The user sent the log. */
    fun recordSent(ctx: Context) {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().putInt(KEY_SKIP_STREAK, 0).apply()
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetProcessState() {
        shownThisProcess = false
    }

    /** Record that the dialog was displayed (updates the monthly cap timestamp). */
    fun markShown(ctx: Context, now: Long = System.currentTimeMillis()) {
        shownThisProcess = true
        PreferenceManager.getDefaultSharedPreferences(ctx)
            .edit().putLong(KEY_LAST_SHOWN, now).apply()
    }

    /** Permanently suppress future prompts. */
    fun neverAsk(ctx: Context) {
        PreferenceManager.getDefaultSharedPreferences(ctx)
            .edit().putBoolean(KEY_NEVER_ASK, true).apply()
    }

    /**
     * Build a mailto: Intent that carries the AI log JSON and the embedded consent text.
     * The email body is plain text to keep it readable in any client.
     */
    fun buildEmailIntent(ctx: Context): Intent {
        val logJson = AiClassificationLog.exportJson(ctx)
        val zipUri = writeLogZip(ctx, logJson)
        val body = buildEmailBody(engineCounts(ctx))
        return Intent(Intent.ACTION_SEND).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(DEVELOPER_EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, EMAIL_SUBJECT)
            putExtra(Intent.EXTRA_TEXT, body)
            if (zipUri != null) {
                putExtra(Intent.EXTRA_STREAM, zipUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun writeLogZip(ctx: Context, logJson: String): Uri? {
        return try {
            val dir = File(ctx.cacheDir, "ai_log_exports").also { it.mkdirs() }
            val zipFile = File(dir, "wimple_ai_log.zip")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("wimple_ai_log.json"))
                zos.write(logJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", zipFile)
        } catch (_: Exception) {
            null
        }
    }

    // ---- Internals ----------------------------------------------------------

    /** Benefit / marketing notices the prefilter skipped (also logs from before `reason`). */
    internal fun isPrefilterSkip(entry: AiClassificationLog.Entry): Boolean =
        entry.stages.any { it.label == "prefilter" } ||
            resultOf(entry)?.optString("reason") == BankNotificationClassifier.REASON_PREFILTER

    /**
     * A run that really failed: ERROR, or UNPARSED without an amount / direction. An UNPARSED
     * row that was extracted but matched no account (rule engine "no mapping", AI similarity
     * miss) is a normal manual-entry row.
     */
    internal fun isFailure(entry: AiClassificationLog.Entry): Boolean {
        val o = resultOf(entry) ?: return true    // no result = failure
        return when (o.optString("state", "UNPARSED")) {
            "ERROR" -> true
            "UNPARSED" -> when (o.optString("reason")) {
                BankNotificationClassifier.REASON_EXTRACT_FAILED -> true
                BankNotificationClassifier.REASON_NO_MAPPING,
                BankNotificationClassifier.REASON_PREFILTER -> false
                else -> !o.has("amount")
            }
            else -> false
        }
    }

    private fun resultOf(entry: AiClassificationLog.Entry): JSONObject? =
        entry.resultJson?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Runs per engine ("ai" / "rule"), e.g. "ai 40, rule 12". Older entries carry no engine: AI. */
    fun engineCounts(ctx: Context): String =
        AiClassificationLog.getAll(ctx)
            .groupingBy { resultOf(it)?.optString("engine")?.takeIf { e -> e.isNotBlank() } ?: ClassifierEngine.AI.wire }
            .eachCount().entries.sortedBy { it.key }
            .joinToString(", ") { "${it.key} ${it.value}" }

    private fun buildEmailBody(engineCounts: String): String = """
[사용자 동의 및 개인정보 처리 안내]

본 이메일에는 Wimple 앱의 은행 알림 자동 분류 진단 로그가 첨부 파일(zip)로 포함되어 있습니다.

■ 수집 목적: 자동 분류 정확도 개선
■ 수집 항목: 은행 앱 알림 제목·본문(텍스트), 분류 단계별 로그
■ 분류 방식별 건수: $engineCounts
■ 보유 기간: 수신일로부터 30일 이내 삭제
■ 제공 대상: 앱 개발자(개인) 외 제3자에게 제공하지 않음

위 내용을 확인하고 사용자가 직접 이 이메일을 전송하는 것으로 동의에 갈음합니다.
""".trimIndent()

    private const val DEVELOPER_EMAIL = "hallower@gmail.com"
    private const val EMAIL_SUBJECT   = "[Wimple] 분류 진단 로그"
}
