package kr.blogspot.charlie0301.wimple

import android.app.Notification
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.widget.Toast
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier
import kr.blogspot.charlie0301.wimple.impl.BankNotifications
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue

// Pixel and One UI wrap notification text in Unicode bidi-isolation marks (U+2068 FIRST
// STRONG ISOLATE / U+2069 POP DIRECTIONAL ISOLATE). They're invisible but break parsers
// that anchor on a bank label at the start of a line. Built from char codes so the marks
// don't sit invisibly in source.
private val BIDI_MARKS = charArrayOf(0x2068.toChar(), 0x2069.toChar())

private fun String.stripBidiMarks(): String {
    if (BIDI_MARKS.none { it in this }) return this
    val sb = StringBuilder(length)
    for (c in this) if (c !in BIDI_MARKS) sb.append(c)
    return sb.toString()
}

class BankNotificationListener : NotificationListenerService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    // The review queue is a JSON blob rewritten on every add; one worker keeps that (and its
    // ordering) off the main thread the system delivers notifications on.

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return

        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        // Two independent downstream consumers — outside.json forwarding and the local review
        // queue — gate independently. If neither is on, drop early so we do no work for users
        // who haven't asked for either feature (the system still wakes us on every notification
        // as long as notification access is granted, regardless of these flags).
        val forwardOn = prefs.getBoolean(KEY_BANK_NOTI_FORWARD, false)
        val localReviewOn = prefs.getBoolean(KEY_BANK_NOTI_LOCAL_REVIEW, false)
        if (!forwardOn && !localReviewOn) return

        val selectedPackages = prefs.getStringSet(KEY_BANK_NOTI_APPS, emptySet()) ?: emptySet()
        if (sbn.packageName !in selectedPackages) return

        if (sbn.notification?.flags?.and(Notification.FLAG_ONGOING_EVENT) != 0) return
        // A group's summary repeats what its members say ("3 new", or the latest one): the
        // members are captured themselves, and the summary made a second copy.
        if (sbn.notification?.flags?.and(Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = sbn.notification?.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        // EXTRA_BIG_TEXT carries the full transaction body (account, amount, balance) for
        // collapsed notifications; EXTRA_TEXT often only carries a one-line summary like
        // "거래내역 알림". Prefer bigText so the Whooing parser sees the actual payload.
        val rawBigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val rawNormalText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val rawText = if (!rawBigText.isNullOrEmpty()) rawBigText else rawNormalText

        // Strip Unicode bidi-isolation marks (U+2068 FSI / U+2069 PDI). Pixel and One UI wrap
        // notification text with these for RTL-safety; they're invisible but defeat parsers
        // that anchor on a bank label at the start of the line.
        // NFKC: full-width digits and decomposed Hangul become the forms every parser here
        // expects, in the stored text as well as in the pre-filter below.
        val title = java.text.Normalizer.normalize(rawTitle.stripBidiMarks(), java.text.Normalizer.Form.NFKC)
        val text = java.text.Normalizer.normalize(rawText.stripBidiMarks(), java.text.Normalizer.Form.NFKC)

        if (title.isBlank() && text.isBlank()) return

        // Drop non-financial notifications (news, rate alerts, promotions) before they enter
        // the review queue and waste 7+ seconds of on-device AI time. Require at least one
        // Korean financial keyword AND a number-with-원 pattern in the combined text.
        // The classifier's prefilter is the authoritative non-transaction list (e.g. "결제 금액
        // 할인(예정)" benefit notices); applying it here keeps those out of the queue instead of
        // leaving them as UNPARSED cards the user has to dismiss one by one.
        // Only the review queue is pre-filtered: forwarding keeps capturing everything it did
        // before the queue existed, so turning review on never changes what is forwarded.
        val queueIt = localReviewOn && looksLikeTransaction(title, text) &&
            BankNotificationClassifier.nonTransactionReason(title, text) == null
        if (!queueIt && !forwardOn) return
        // A sign-in or verification code is no transaction, and has no place on Whooing's
        // server: it used to be forwarded with everything else.
        val forwardIt = forwardOn && !isCodeNotice(title, text)
        if (!queueIt && !forwardIt) return

        // Resolve the source app's user-facing label (e.g. "카카오뱅크") at capture time so the
        // forwarded payload carries it even if the app is later uninstalled. Falls back to the
        // package name if the label can't be resolved.
        val appLabel = try {
            val info = applicationContext.packageManager.getApplicationInfo(sbn.packageName, 0)
            applicationContext.packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            sbn.packageName
        }

        // Mirror the same notification into the local review queue when that feature is on.
        // Independent of forwarding: a user with only AI classification on still gets queued
        // entries; one with only forwarding on gets the outside.json path; both on duplicates
        // (the dual-use warning in settings owns that tradeoff).
        if (queueIt) {
            val app = applicationContext
            val pkg = sbn.packageName
            val postTime = sbn.postTime
            queueWorker.execute {
                val reviewResult = LocalReviewQueue.add(app, pkg, appLabel, title, text, postTime)
                Log.d(LOG_TAG, "review queue (count=${reviewResult.count}, added=${reviewResult.added})")
            }
        }

        if (!forwardIt) return

        val (count, added) = BankNotifications.add(
            applicationContext,
            sbn.packageName,
            appLabel,
            title,
            text,
            sbn.postTime
        )
        Log.d(LOG_TAG, "captured notification from $appLabel (${sbn.packageName}) (stored=$count, added=$added)")

        // If this was a duplicate of the previous entry, don't re-toast or re-trigger the
        // threshold flush — count didn't actually grow.
        if (!added) return

        if (prefs.getBoolean(KEY_BANK_NOTI_TOAST, true)) {
            mainHandler.post {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.bank_noti_toast_stored, count),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        if (count >= BankNotifications.threshold(applicationContext)) {
            val showToast = prefs.getBoolean(KEY_BANK_NOTI_TOAST, true)
            val started = BankNotifications.forwardToWhooing(applicationContext) { success ->
                Log.d(LOG_TAG, "forward to whooing done: success=$success")
                if (showToast) {
                    val msgId = if (success) R.string.bank_noti_toast_sent else R.string.bank_noti_toast_send_failed
                    Toast.makeText(applicationContext, msgId, Toast.LENGTH_SHORT).show()
                }
            }
            if (!started && showToast) {
                // Either not authed or another send in progress; pending data is preserved for retry.
                Log.d(LOG_TAG, "forward to whooing not started; will retry later")
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // no-op
    }

    companion object {
        private const val LOG_TAG = "BankNotiListener"
        // One for the process: the service may be bound and unbound many times.
        private val queueWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

        // SharedPreferences key string is unchanged ("pref_bankNotiEnable") so existing
        // installations don't lose their forward toggle state. The Kotlin name is what's
        // updated to reflect the post-split semantics: this flag now governs ONLY the
        // outside.json/forwarding path, not the listener as a whole.
        const val KEY_BANK_NOTI_FORWARD = "pref_bankNotiEnable"
        const val KEY_BANK_NOTI_APPS = "pref_bankNotiApps"
        const val KEY_BANK_NOTI_CUSTOM_APPS = "pref_bankNotiCustomApps"
        const val KEY_BANK_NOTI_THRESHOLD = "pref_bankNotiThreshold"
        const val KEY_BANK_NOTI_TOAST = "pref_bankNotiToast"
        const val KEY_BANK_NOTI_SEND_NOW = "pref_bankNotiSendNow"
        const val KEY_BANK_NOTI_VIEW_LIST = "pref_bankNotiViewList"
        const val KEY_BANK_NOTI_VIEW_UNSUPPORTED = "pref_bankNotiViewUnsupported"
        const val KEY_BANK_NOTI_ADD_APP = "pref_bankNotiAddApp"
        const val KEY_BANK_NOTI_ACCESS_INFO_SHOWN = "pref_bankNotiAccessInfoShown"
        const val KEY_BANK_NOTI_ACCESS_REQUESTED = "pref_bankNotiAccessRequested"
        const val KEY_BANK_NOTI_SORT_ORDER = "pref_bankNotiSortOrder"
        const val KEY_BANK_NOTI_INITIAL_PICKER_DONE = "pref_bankNotiInitialPickerDone"
        // Set when the initial bank-app picker is launched from the AI-classification enable
        // flow. Cleared by the first onResume that sees it, which then navigates to
        // BankNotificationReviewActivity so the tutorial dialog fires immediately.
        const val KEY_LOCAL_REVIEW_POST_PICKER_PENDING = "pref_localReviewPostPickerPending"
        const val KEY_BANK_NOTI_LOCAL_REVIEW = "pref_bankNotiLocalReview"
        // One-shot — set after the user acknowledges the on-device-AI data-handling notice
        // shown the first time KEY_BANK_NOTI_LOCAL_REVIEW is turned on. Cleared on logout
        // via the default-prefs blanket clear so a new account on the same device sees it
        // again. This replaces the old first-launch BiometricOnboarding popup as the app's
        // entry-time disclosure surface.
        const val KEY_BANK_NOTI_LOCAL_REVIEW_INFO_SHOWN = "pref_bankNotiLocalReviewInfoShown"

        /**
         * Returns true only when the notification looks like a financial transaction.
         * Requires both:
         *  - a Korean banking keyword (출금, 입금, 결제, 이체, 승인, 납부, 신용, 일시불…)
         *  - an amount, either 원-suffixed (e.g. "21,000원") or KRW-prefixed (e.g. "KRW83,300"
         *    — the format Hana Card's overseas-payment SMS uses instead of a trailing 원)
         * Exchange-rate alerts, brokerage news, and promotional pushes all fail this check
         * and are silently dropped before entering the review queue.
         */
        private val TRANSACTION_KEYWORD_REGEX =
            Regex("""출금|입금|결제|이체|송금|승인|납부|지출|적립|환급|신용|일시불|취소""")
        private val AMOUNT_PATTERN_REGEX = Regex("""\d[\d,]*원""")
        private val KRW_PREFIXED_AMOUNT_REGEX = Regex("""KRW\s*\d[\d,]*""")
        // Foreign currency amounts (e.g. "USD 29.99", "EUR 15.00") found in overseas card approval notifications.
        // Previously missing here, which caused overseas payments to be dropped before entering review queue.
        private val FOREIGN_AMOUNT_REGEX = Regex("""(?:USD|JPY|EUR|CNY|GBP|KRW)\s*\d[\d,.]*""")
        // Phrases that indicate non-transaction notifications (ads, billing statements, failed transactions)
        private val NON_TRANSACTION_PHRASES = listOf(
            "(광고)", "결제 실패", "결제실패", "승인거절", "승인 거절", "한도초과",
            "잔액부족", "잔액이 부족", "결제예정금액", "결제 예정 금액", "청구예정",
            "이용대금명세서", "쿠폰 받아요", "선착순 쿠폰", "쿠폰 오픈"
        )

        private val CODE_NOTICE_REGEX = Regex("""인증\s*번호|인증\s*코드|보안\s*코드|OTP|일회용\s*비밀번호|본인\s*확인|로그인\s*알림|비밀번호\s*변경""")

        /** A sign-in, verification-code or security notice: one with no amount in it. */
        fun isCodeNotice(title: String, text: String): Boolean {
            val combined = java.text.Normalizer.normalize("$title $text", java.text.Normalizer.Form.NFKC)
            if (!CODE_NOTICE_REGEX.containsMatchIn(combined)) return false
            return !(AMOUNT_PATTERN_REGEX.containsMatchIn(combined) ||
                KRW_PREFIXED_AMOUNT_REGEX.containsMatchIn(combined) ||
                FOREIGN_AMOUNT_REGEX.containsMatchIn(combined))
        }

        fun looksLikeTransaction(title: String, text: String): Boolean {
            // Full-width digits ("１２，０００원") and decomposed Hangul fail the ASCII-only
            // patterns below; normalize first so such alerts reach the classifier at all.
            val combined = java.text.Normalizer.normalize("$title $text", java.text.Normalizer.Form.NFKC)
            if (NON_TRANSACTION_PHRASES.any { combined.contains(it) }) return false
            return TRANSACTION_KEYWORD_REGEX.containsMatchIn(combined) &&
                (AMOUNT_PATTERN_REGEX.containsMatchIn(combined) ||
                    KRW_PREFIXED_AMOUNT_REGEX.containsMatchIn(combined) ||
                    FOREIGN_AMOUNT_REGEX.containsMatchIn(combined))
        }

        fun isNotificationAccessGranted(ctx: Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            return grants(flat, ctx.packageName)
        }

        /**
         * Whether the system's list of notification listeners names this app. Matched by
         * package: an app whose name only starts with ours used to count as us.
         */
        @androidx.annotation.VisibleForTesting
        internal fun grants(flat: String, packageName: String): Boolean =
            flat.split(":").any { android.content.ComponentName.unflattenFromString(it)?.packageName == packageName }

        /** Whether the system has this listener connected in this process. */
        @Volatile
        var connected = false
            private set

        /**
         * Access is granted but the listener is not connected: the system can drop it (an
         * update, a crash, memory) and only binds it again much later, if at all. Bank
         * notifications that came meanwhile were never seen.
         */
        fun rebindIfDropped(ctx: Context): Boolean {
            if (connected || !isNotificationAccessGranted(ctx)) return false
            return try {
                requestRebind(android.content.ComponentName(ctx, BankNotificationListener::class.java))
                Log.i(LOG_TAG, "listener not connected; asked the system to bind it again")
                true
            } catch (e: RuntimeException) {
                Log.w(LOG_TAG, "rebind refused: ${e.javaClass.simpleName}")
                false
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun setConnectedForTest(value: Boolean) { connected = value }
    }
}
