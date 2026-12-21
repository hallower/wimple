package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.os.Looper
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.model.Account
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * A one-tap confirm must finish (or be visibly unresolved) even when the screen that started
 * it is gone, and a row must never be bookable twice while its request is out.
 */
@RunWith(RobolectricTestRunner::class)
class ConfirmBookingsTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private val card = Account("liabilities", "x34", "account", "하나카드", "", "", "", "")
    private val food = Account("expenses", "x41", "account", "식비", "", "", "", "")

    private var t = 1_797_814_800_000L
    private var sendCount = 0
    private var pendingDone: ((Boolean?) -> Unit)? = null
    private var sendResult = true
    private val outcomes = mutableListOf<ConfirmBookings.Outcome>()

    @Before
    fun setUp() {
        ConfirmBookings.resetForTest()
        ConfirmBookings.worker = java.util.concurrent.Executor { it.run() }
        ConfirmBookings.clock = { t }
        ConfirmBookings.accountsProvider = { listOf(card, food) }
        ConfirmBookings.sender = { _, done ->
            sendCount++
            pendingDone = done
            sendResult
        }
        ConfirmBookings.listener = object : ConfirmBookings.Listener {
            override fun onOutcome(outcome: ConfirmBookings.Outcome) { outcomes += outcome }
        }
        LocalReviewQueue.clear(ctx)
        MerchantMappingDBHandler(ctx).clear()
        ExtractionExampleDBHandler(ctx).clear()
    }

    @After
    fun tearDown() {
        ConfirmBookings.resetForTest()
        ConfirmBookings.clock = { System.currentTimeMillis() }
        ConfirmBookings.accountsProvider = { WimpleImpl.getInstance()?.cachedAccounts.orEmpty() }
    }

    private fun queued(): LocalReviewQueue.ReviewItem {
        LocalReviewQueue.add(ctx, "com.hanaskcard.paycla", "하나카드", "(결제) 3,500원",
            "편의점알파 / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원", t)
        return LocalReviewQueue.getAll(ctx).last()
    }

    private val result = BankNotificationClassifier.Result(
        state = BankNotificationClassifier.State.READY, kind = "expense", merchant = "편의점알파",
        amount = 3500.0, leftAccountId = food.id, leftAccountTitle = food.title,
        rightAccountId = card.id, rightAccountTitle = card.title,
        source = BankNotificationClassifier.Source.MAPPING, confidence = 1.0
    )

    private fun answer(status: Boolean) {
        pendingDone!!(status)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun row(id: String) = LocalReviewQueue.getAll(ctx).firstOrNull { it.id == id }

    @Test
    fun submit_marksRow_andSuccessRemovesItAndLearns() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        assertEquals(1, sendCount)
        assertTrue(ConfirmBookings.isInFlight(item.id))
        val marked = row(item.id)!!
        assertEquals(t, marked.bookingAt)
        assertEquals(ConfirmBookings.State.IN_FLIGHT, ConfirmBookings.stateOf(marked))

        answer(true)
        assertNull("booked row leaves the queue", row(item.id))
        assertFalse(ConfirmBookings.isInFlight(item.id))
        assertNotNull("mapping learned", MerchantMappingDBHandler(ctx).find("편의점알파", "expense"))
        assertEquals(listOf(true), outcomes.map { it.success })
        // D1: the example keeps the title, where card apps print the amount.
        val example = ExtractionExampleDBHandler(ctx).findAll().single()
        assertEquals("(결제) 3,500원", example.notificationTitle)
        assertEquals(3500L, example.amount)
    }

    /**
     * The answer is handled off the main thread, and the list on screen still holds the row
     * as it read it before. Until the screen has been told, that row must read as "being
     * booked", not flash "check the record" as if the answer had been lost.
     */
    @Test
    fun aRowTheScreenStillHolds_readsAsBeingBooked_untilTheScreenIsTold_afterAFailure() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        val onScreen = row(item.id)!!

        pendingDone!!(false)

        assertEquals(ConfirmBookings.State.IN_FLIGHT, ConfirmBookings.stateOf(onScreen))
        assertTrue("and it cannot be sent a second time meanwhile", ConfirmBookings.isInFlight(item.id))
        assertTrue(outcomes.isEmpty())

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false), outcomes.map { it.success })
        assertEquals("the refreshed row can be confirmed again", ConfirmBookings.State.NONE, ConfirmBookings.stateOf(row(item.id)!!))
        assertFalse(ConfirmBookings.isInFlight(item.id))
    }

    /** Signed out, and someone else signed in, while the answer was out. */
    @Test
    fun anAnswerAfterTheUserChanged_teachesNothing() {
        ConfirmBookings.userProvider = { "u1" }
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        ConfirmBookings.userProvider = { "u2" }

        answer(true)

        assertNull(row(item.id))
        assertNull(MerchantMappingDBHandler(ctx).find("편의점알파", "expense"))
        assertTrue(ExtractionExampleDBHandler(ctx).findAll().isEmpty())
    }

    /** The user moved to another ledger while the answer was out: the entry went to the first. */
    @Test
    fun anAnswerAfterALedgerSwitch_isLearnedForTheLedgerBookedInto() {
        kr.blogspot.charlie0301.wimple.impl.WimpleImpl.getInstance().resetForTest()
        val settings = ctx.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
        settings.edit().putString("section_id", "s1").commit()
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        settings.edit().putString("section_id", "s2").commit()

        answer(true)

        assertNotNull(MerchantMappingDBHandler(ctx, MerchantMappingDBHandler.storeName(ctx, "s1")).find("편의점알파", "expense"))
        assertNull(MerchantMappingDBHandler(ctx, MerchantMappingDBHandler.storeName(ctx, "s2")).find("편의점알파", "expense"))
    }

    /** No answer after the request went out: the row may be booked, so it keeps its mark. */
    @Test
    fun aLostAnswer_keepsTheMark_learnsNothing_andReadsAsUnknown() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))

        pendingDone!!(null)
        shadowOf(Looper.getMainLooper()).idle()

        val stored = row(item.id)!!
        assertEquals(t, stored.bookingAt)
        assertEquals(ConfirmBookings.State.UNKNOWN, ConfirmBookings.stateOf(stored))
        assertFalse(ConfirmBookings.isInFlight(item.id))
        assertNull(MerchantMappingDBHandler(ctx).find("편의점알파", "expense"))
        assertEquals(listOf(false to true), outcomes.map { it.success to it.unknown })
    }

    @Test
    fun aRowTheScreenStillHolds_readsAsBeingBooked_untilTheScreenIsTold_afterASuccess() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        val onScreen = row(item.id)!!

        pendingDone!!(true)

        assertNull("already out of the queue", row(item.id))
        assertEquals(ConfirmBookings.State.IN_FLIGHT, ConfirmBookings.stateOf(onScreen))

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true), outcomes.map { it.success })
        assertFalse(ConfirmBookings.isInFlight(item.id))
    }

    @Test
    fun mergedTransfer_bothLegsAreInFlight_untilTheAnswer() {
        val a = queued()
        LocalReviewQueue.add(ctx, "com.smg.spbs", "MG새마을금고", "", "[입금] 3,500원 홍길동", t + 1)
        val b = LocalReviewQueue.getAll(ctx).last()
        assertTrue(ConfirmBookings.submit(ctx, a, result, food, card, partnerItem = b))
        assertTrue(ConfirmBookings.isInFlight(a.id))
        assertTrue("the partner leg is in flight too", ConfirmBookings.isInFlight(b.id))
        assertEquals(ConfirmBookings.State.IN_FLIGHT, ConfirmBookings.stateOf(row(b.id)!!))
        assertFalse("the partner can't start its own request", ConfirmBookings.submit(ctx, b, result, food, card))
        answer(true)
        assertNull(row(a.id)); assertNull(row(b.id))
        assertFalse(ConfirmBookings.isInFlight(b.id))
    }

    @Test
    fun failure_clearsMark_keepsRow() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        answer(false)
        val kept = row(item.id)!!
        assertNull(kept.bookingAt)
        assertEquals(ConfirmBookings.State.NONE, ConfirmBookings.stateOf(kept))
        assertNull(MerchantMappingDBHandler(ctx).find("편의점알파", "expense"))
        assertEquals(listOf(false), outcomes.map { it.success })
    }

    @Test
    fun secondSubmitWhileInFlight_isRefused() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        assertFalse(ConfirmBookings.submit(ctx, item, result, food, card))
        assertEquals("only one request left the device", 1, sendCount)
        answer(true)
        assertNull(row(item.id))
    }

    @Test
    fun notSent_leavesNoMark() {
        sendResult = false
        val item = queued()
        assertFalse(ConfirmBookings.submit(ctx, item, result, food, card))
        assertNull(row(item.id)!!.bookingAt)
        assertFalse(ConfirmBookings.isInFlight(item.id))
    }

    @Test
    fun outcomeStillHandled_afterListenerLeft() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        ConfirmBookings.listener = null   // the screen paused
        answer(true)
        assertNull("row removed without a screen", row(item.id))
        assertNotNull(MerchantMappingDBHandler(ctx).find("편의점알파", "expense"))
    }

    @Test
    fun markWithoutRequest_isUnknown_asAfterProcessDeath() {
        val item = queued()
        LocalReviewQueue.setBooking(ctx, item.id, t - 1000)
        assertEquals(ConfirmBookings.State.UNKNOWN, ConfirmBookings.stateOf(row(item.id)!!))
    }

    @Test
    fun staleRequest_isUnknown() {
        val item = queued()
        assertTrue(ConfirmBookings.submit(ctx, item, result, food, card))
        t += ConfirmBookings.STALE_MS + 1
        assertEquals(ConfirmBookings.State.UNKNOWN, ConfirmBookings.stateOf(row(item.id)!!))
    }

    @Test
    fun mergedTransfer_marksAndRemovesBothLegs() {
        val inflow = queued()
        LocalReviewQueue.add(ctx, "com.smg.spbs", "MG새마을금고", "", "[출금] 3,500원 잔액 1,000원 홍길동", t + 1)
        val outflow = LocalReviewQueue.getAll(ctx).last()
        val transfer = result.copy(kind = "transfer", merchant = "계좌이체",
            source = BankNotificationClassifier.Source.TRANSFER)
        assertTrue(ConfirmBookings.submit(ctx, inflow, transfer, food, card, partnerItem = outflow))
        assertNotNull(row(outflow.id)!!.bookingAt)
        answer(true)
        assertNull(row(inflow.id)); assertNull(row(outflow.id))
    }
}
