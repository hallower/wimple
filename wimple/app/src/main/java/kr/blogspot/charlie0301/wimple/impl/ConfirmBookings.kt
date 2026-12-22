package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * One-tap bookings from the review queue, kept alive for the whole process rather than one
 * screen. The request to Whooing is fire-and-forget, so the screen that started it may be
 * paused or gone by the time the answer comes; this object still hears the answer (through a
 * per-request callback, not the global response listener) and finishes the booking: learning,
 * removing the row from the queue. The row carries [LocalReviewQueue.ReviewItem.bookingAt] from
 * request to answer, so no screen offers [확정] on it twice.
 */
object ConfirmBookings {

    private const val LOG_TAG = "ConfirmBookings"

    /** A request older than this with no answer is treated as lost. */
    const val STALE_MS = 2 * 60 * 1000L

    data class Booking(
        val item: LocalReviewQueue.ReviewItem,
        val partnerItem: LocalReviewQueue.ReviewItem?,
        val result: BankNotificationClassifier.Result,
        val lAcc: Account,
        val rAcc: Account,
        val startedAt: Long,
        /** The user and the learning store of the ledger the entry is booked into, as sent. */
        val user: String = "",
        val store: String = ""
    )

    /** [unknown]: no answer came after the request went out, so it may be booked (not [success]). */
    data class Outcome(val booking: Booking, val success: Boolean, val unknown: Boolean = false)

    /** The review screen, while it is in front: told of every outcome for toasts and refresh. */
    interface Listener {
        fun onOutcome(outcome: Outcome)
    }

    enum class State {
        /** No booking request on this row. */
        NONE,
        /** Sent; the answer is still expected in this process. */
        IN_FLIGHT,
        /** Sent, but the answer is lost (process died, or [STALE_MS] passed): it may or may not be booked. */
        UNKNOWN
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = LinkedHashMap<String, Booking>()
    /** Learning writes and queue updates after a reply run here, never on the main thread. */
    @VisibleForTesting
    internal var worker: Executor = Executors.newSingleThreadExecutor()

    @Volatile
    var listener: Listener? = null

    // Seams for tests; [resetForTest] puts every one back.
    private val defaultClock: () -> Long = { System.currentTimeMillis() }
    private val defaultAccountsProvider: () -> Collection<Account> =
        { WimpleImpl.getInstance()?.cachedAccounts.orEmpty() }
    private val defaultSender: (Booking, (Boolean?) -> Unit) -> Boolean = { booking, done ->
        val wimple = WimpleImpl.getInstance()
        // Dated when the notification arrived, not when the user got round to confirming:
        // a weekend's notifications confirmed on Monday belong to their own days.
        wimple != null && wimple.makeEntry(
            booking.item.time, booking.lAcc, booking.rAcc,
            booking.result.merchant.orEmpty(), booking.result.amount, ""
        ) { status, _ -> done(status) }
    }
    @VisibleForTesting
    internal var clock: () -> Long = defaultClock
    @VisibleForTesting
    internal var accountsProvider: () -> Collection<Account> = defaultAccountsProvider
    private val defaultUserProvider: () -> String = { WimpleImpl.getInstance()?.userID.orEmpty() }
    /** The signed-in user; see [Booking.user]. */
    @VisibleForTesting
    internal var userProvider: () -> String = defaultUserProvider
    /**
     * Sends the request; calls `done(status)` from any thread, with null when no answer came
     * after the request went out. Returns false when nothing was sent.
     */
    @VisibleForTesting
    internal var sender: (Booking, (Boolean?) -> Unit) -> Boolean = defaultSender

    /** True for the row that started a request and, for a merged transfer, its partner leg. */
    fun isInFlight(itemId: String): Boolean = synchronized(inFlight) {
        inFlight.containsKey(itemId) || inFlight.values.any { it.partnerItem?.id == itemId }
    }

    fun stateOf(item: LocalReviewQueue.ReviewItem): State {
        val at = item.bookingAt ?: return State.NONE
        if (!isInFlight(item.id)) return State.UNKNOWN
        return if (clock() - at > STALE_MS) State.UNKNOWN else State.IN_FLIGHT
    }

    /**
     * Main thread. Marks the row(s), sends the request and returns true; false when nothing
     * was sent (already in flight, or the request could not be started), in which case
     * nothing is marked.
     */
    fun submit(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        result: BankNotificationClassifier.Result,
        lAcc: Account,
        rAcc: Account,
        partnerItem: LocalReviewQueue.ReviewItem? = null
    ): Boolean {
        val app = ctx.applicationContext
        val booking = Booking(item, partnerItem, result, lAcc, rAcc, clock(),
            user = userProvider(), store = MerchantMappingDBHandler.storeName(app))
        synchronized(inFlight) {
            if (isInFlight(item.id) || (partnerItem != null && isInFlight(partnerItem.id))) return false
            inFlight[item.id] = booking
        }
        LocalReviewQueue.setBooking(app, item.id, booking.startedAt)
        partnerItem?.let { LocalReviewQueue.setBooking(app, it.id, booking.startedAt) }
        val sent = try {
            sender(booking) { status -> worker.execute { complete(app, booking, status) } }
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "send failed for ${item.id}", t)
            false
        }
        if (!sent) {
            synchronized(inFlight) { inFlight.remove(item.id) }
            LocalReviewQueue.setBooking(app, item.id, null)
            partnerItem?.let { LocalReviewQueue.setBooking(app, it.id, null) }
        }
        return sent
    }

    private fun complete(app: Context, booking: Booking, status: Boolean?) {
        // Queue first, in-flight set last: a refresh in between must not read the row as
        // "answer lost" (mark still set, nothing in flight). "Last" means on the main thread,
        // together with telling the screen: until then the list may still hold the row as it
        // read it before the answer, mark included.
        if (status == true) {
            try {
                learn(app, booking)
            } catch (t: Throwable) {
                // The entry is booked either way; never let learning keep the row in the queue.
                Log.w(LOG_TAG, "learning failed for ${booking.item.id}", t)
            }
            LocalReviewQueue.removeById(app, booking.item.id)
            booking.partnerItem?.let { LocalReviewQueue.removeById(app, it.id) }
        } else if (status == false) {
            LocalReviewQueue.setBooking(app, booking.item.id, null)
            booking.partnerItem?.let { LocalReviewQueue.setBooking(app, it.id, null) }
        }
        // No answer: the mark stays, so the row reads "check booking" once out of flight
        // and is not offered as a plain [확정] that could book it twice.
        mainHandler.post {
            synchronized(inFlight) { inFlight.remove(booking.item.id) }
            listener?.onOutcome(Outcome(booking, status == true, unknown = status == null))
        }
    }

    private fun learn(app: Context, booking: Booking) {
        // Signed out (or someone else signed in) while the answer was out: what this booking
        // teaches belongs to a user whose data is gone, and must not seed the next one's.
        if (booking.user != userProvider()) {
            Log.w(LOG_TAG, "the user changed while booking ${booking.item.id}; nothing learned")
            return
        }
        val result = booking.result
        val item = booking.item
        val merchant = result.merchant.orEmpty()
        val kind = result.kind.orEmpty()
        // Cancellations carry reversed accounts, and bank/account names ("MG새마을금고",
        // "계좌이체") aren't merchants — learning either poisons every later notification.
        // The rule engine also refuses the user's own name (issue #26 stage 4).
        val engine = ClassifierEngine.fromWire(result.engine) ?: ClassifierEngine.AI
        // A merged transfer teaches no merchant either, even one booked under a monthly item's
        // name: neither notification says that name.
        val learnable = !result.refund && booking.partnerItem == null && BankNotificationClassifier.isLearnable(
            app, merchant, item.appLabel, accountsProvider(), engine
        )
        if (learnable && merchant.isNotBlank() && kind.isNotBlank()) {
            // The ledger the entry went to, not the one open now: the user may have switched.
            MerchantMappingDBHandler(app, booking.store.ifEmpty { MerchantMappingDBHandler.storeName(app) }).upsert(
                merchant, kind,
                booking.lAcc.what, booking.lAcc.id,
                booking.rAcc.what, booking.rAcc.id
            )
            // Snapshot the (notification body → confirmed extraction) pair so future
            // extractFields() prompts can ground the model in the user's own bank-app
            // formats. One-tap confirms imply the AI's extraction was accepted as-is,
            // so the result fields are de-facto labels.
            val amount = result.amount?.takeIf { it > 0.0 }?.toLong() ?: 0L
            if (amount > 0L && item.text.isNotBlank()) {
                // The title goes with the body: card apps print the amount only in the title
                // ("(결제) 3,500원"), so a body-only example would teach the model to invent it.
                ExtractionExampleDBHandler(app).upsert(item.text, kind, merchant, amount, notificationTitle = item.title)
            }
        }
        val partner = booking.partnerItem
        if (partner != null) {
            // A merged own-account transfer names the user on both legs: remember the name.
            OwnerNames.learnFromMergedTransfer(app, listOf(item, partner))
            ShadowMode.onMerged(app, listOf(item.id, partner.id), result.amount ?: 0.0, booking.lAcc, booking.rAcc)
        } else {
            ShadowMode.onBooked(app, item.id, ShadowMode.VIA_CONFIRM, kind, merchant, result.amount, booking.lAcc, booking.rAcc)
        }
    }

    /** Forgets every booking and restores the production seams. */
    @VisibleForTesting
    internal fun resetForTest() {
        synchronized(inFlight) { inFlight.clear() }
        listener = null
        worker = Executors.newSingleThreadExecutor()
        clock = defaultClock
        accountsProvider = defaultAccountsProvider
        userProvider = defaultUserProvider
        sender = defaultSender
    }
}
