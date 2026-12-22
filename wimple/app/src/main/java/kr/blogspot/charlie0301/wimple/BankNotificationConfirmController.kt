package kr.blogspot.charlie0301.wimple

import android.widget.Toast
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier
import kr.blogspot.charlie0301.wimple.impl.ConfirmBookings
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.model.Account

/**
 * Drives one-tap [확정], [이체 합치기] and bulk-confirm from the review queue. The requests
 * themselves live in [ConfirmBookings], which outlives this screen: a booking started here
 * finishes (learning, queue removal) even if the user leaves before Whooing answers. This
 * controller only sequences a batch and shows the outcomes while the screen is in front.
 *
 * Caller responsibilities:
 *  - Run on the main thread.
 *  - Call [attach] in onResume and [release] in onPause.
 */
class BankNotificationConfirmController(
    private val activity: BankNotificationReviewActivity,
    private val onComplete: () -> Unit
) : ConfirmBookings.Listener {

    private val pending = ArrayDeque<Pair<LocalReviewQueue.ReviewItem, BankNotificationClassifier.Result>>()
    /** Queue id of the booking this batch is waiting on. */
    private var active: String? = null

    /** Confirm a single READY row. */
    fun confirmOne(item: LocalReviewQueue.ReviewItem, result: BankNotificationClassifier.Result) {
        if (busy()) {
            toast(activity.getString(R.string.bank_noti_review_confirm_busy))
            return
        }
        pending.addLast(item to result)
        startNext()
    }

    /**
     * 두 알림(입금 알림, 출금 알림)을 하나의 이체 거래로 합쳐 확정한다.
     * Whooing 규칙: 입금 받는 계좌(inflowAcc)가 왼쪽(차변), 입금 한 계좌(outflowAcc)가 오른쪽(대변).
     * [monthlyName]: 월별 거래로 등록할 때 그 항목의 이름. 계좌도 그 항목의 계좌를 넘긴다.
     */
    fun confirmMerged(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        inflowAcc: Account,
        outflowAcc: Account,
        amount: Double,
        monthlyName: String? = null
    ) {
        if (busy() || ConfirmBookings.isInFlight(inflowItem.id) || ConfirmBookings.isInFlight(outflowItem.id)) {
            toast(activity.getString(R.string.bank_noti_review_confirm_busy))
            return
        }
        val result = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY,
            kind = "transfer",
            merchant = monthlyName ?: BankNotificationClassifier.TRANSFER_MERCHANT,
            amount = amount,
            leftAccountId = inflowAcc.id,
            leftAccountTitle = inflowAcc.title,
            rightAccountId = outflowAcc.id,
            rightAccountTitle = outflowAcc.title,
            source = if (monthlyName != null) BankNotificationClassifier.Source.MONTHLY
                else BankNotificationClassifier.Source.TRANSFER,
            confidence = 1.0
        )
        if (ConfirmBookings.submit(activity, inflowItem, result, inflowAcc, outflowAcc, partnerItem = outflowItem)) {
            active = inflowItem.id
            onComplete()
        } else {
            toast(activity.getString(R.string.bank_noti_review_confirm_failed))
        }
    }

    /** Process a list of (item, result) sequentially; prior queue is replaced. */
    fun confirmBatch(items: List<Pair<LocalReviewQueue.ReviewItem, BankNotificationClassifier.Result>>) {
        if (busy()) {
            toast(activity.getString(R.string.bank_noti_review_confirm_busy))
            return
        }
        if (items.isEmpty()) return
        pending.addAll(items)
        startNext()
    }

    /** The screen is in front: receive outcomes. */
    fun attach() {
        ConfirmBookings.listener = this
    }

    /**
     * The screen is leaving. Rows not yet sent are dropped (nothing was booked for them);
     * the request in flight, if any, completes on its own in [ConfirmBookings].
     */
    fun release() {
        pending.clear()
        active = null
        if (ConfirmBookings.listener === this) ConfirmBookings.listener = null
    }

    // -------------------- internals --------------------

    private fun busy() = active != null || pending.isNotEmpty()

    private fun startNext() {
        if (pending.isEmpty()) {
            onComplete()
            return
        }
        val (snapshot, result) = pending.removeFirst()
        // The batch holds snapshots; the user may have dismissed, re-linked or retried a row
        // while the earlier ones were being sent. Book only what is still there, unchanged.
        val item = LocalReviewQueue.find(activity, snapshot.id)
        if (item == null || item.classificationJson != snapshot.classificationJson) {
            startNext()
            return
        }

        // Validate the row has everything we need to fire-and-forget. Anything missing → skip
        // and continue (don't fail the whole batch on one bad row).
        val merchant = result.merchant?.takeIf { it.isNotBlank() }
        val kind = result.kind?.takeIf { it.isNotBlank() }
        val amount = result.amount?.takeIf { it > 0.0 }
        val lId = result.leftAccountId?.takeIf { it.isNotBlank() }
        val rId = result.rightAccountId?.takeIf { it.isNotBlank() }
        if (merchant == null || kind == null || amount == null || lId == null || rId == null) {
            toast(activity.getString(R.string.bank_noti_review_confirm_skip_invalid))
            startNext()
            return
        }
        if (ConfirmBookings.isInFlight(item.id)) {
            // Already sent; never book a row twice. A row whose answer was lost (mark set, not
            // in flight) is shown as such and may be sent again once the user has checked.
            toast(activity.getString(R.string.bank_noti_review_confirm_busy))
            startNext()
            return
        }

        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        val lAcc = accounts.firstOrNull { it.id == lId }
        val rAcc = accounts.firstOrNull { it.id == rId }
        if (lAcc == null || rAcc == null) {
            // Suggested account no longer exists — could happen after a rename in Whooing.
            // Skip and let the user fix it via [수동 입력].
            toast(activity.getString(R.string.bank_noti_review_confirm_skip_invalid))
            startNext()
            return
        }
        if (lAcc.id == rAcc.id) {
            toast(activity.getString(R.string.bank_noti_review_merge_same_account))
            startNext()
            return
        }

        if (ConfirmBookings.submit(activity, item, result, lAcc, rAcc)) {
            active = item.id
            // Show the row as "booking" right away.
            onComplete()
        } else {
            toast(activity.getString(R.string.bank_noti_review_confirm_failed))
            pending.clear()
            onComplete()
        }
    }

    override fun onOutcome(outcome: ConfirmBookings.Outcome) {
        val booking = outcome.booking
        if (outcome.success) {
            if (booking.partnerItem != null) {
                toast(activity.getString(R.string.bank_noti_review_merge_transfer_success, booking.rAcc.title, booking.lAcc.title))
            } else {
                toast(activity.getString(R.string.bank_noti_review_confirm_success_format, booking.result.merchant.orEmpty()))
            }
        } else if (outcome.unknown) {
            toast(activity.getString(R.string.bank_noti_review_confirm_unknown))
        } else {
            toast(activity.getString(R.string.bank_noti_review_confirm_failed))
        }

        // Refresh after every row so the user sees the queue shrink in real time during a
        // batch. The activity's adapter pulls from the queue store, so this is enough.
        onComplete()

        if (booking.item.id == active) {
            active = null
            if (pending.isNotEmpty()) startNext()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }
}
