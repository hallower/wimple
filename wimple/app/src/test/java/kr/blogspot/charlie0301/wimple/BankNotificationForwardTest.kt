package kr.blogspot.charlie0301.wimple

import android.app.Application
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.BankNotifications
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Forwarding captured bank notifications to Whooing: what the server's answer does to the
 * notifications waiting on the phone.
 */
@RunWith(RobolectricTestRunner::class)
class BankNotificationForwardTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val outside = "api/entries/outside.json"

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        BankNotifications.clear(app)
        BankNotifications.clearRejected(app)
        val warm = Robolectric.buildActivity(WimpleActivity::class.java).setup()
        drainUntil { wimple.isInitializedFinished }
        warm.pause().stop().destroy()
        idleMain()
        BankNotifications.add(app, "com.kakaobank.channel", "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_814_800_000L)
        BankNotifications.add(app, "com.kakaobank.channel", "카카오뱅크", "출금 3,000원", "입출금통장(4321) → 편의점알파", 1_797_814_860_000L)
    }

    @After
    fun tearDown() {
        BankNotifications.clear(app)
        BankNotifications.clearRejected(app)
        fake.close()
        wimple.resetForTest()
    }

    /** Sends what is stored and returns whether the send was reported as a success. */
    private fun forward(): Boolean {
        var result: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { result = it })
        drainUntil { result != null }
        return result!!
    }

    private fun waiting() = BankNotifications.count(app) + BankNotifications.pendingCount(app)

    // -------------------- what is kept waiting --------------------

    private val kakao = "com.kakaobank.channel"

    /**
     * The system posts a notification again (panel opened, group reflowed) with its original
     * time. With another notification in between, the copy was stored and forwarded twice.
     */
    @Test
    fun aRepostOfAnEarlierNotification_isNotStoredAgain() {
        val again = BankNotifications.add(app, kakao, "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_814_800_000L)

        assertFalse(again.added)
        assertEquals(2, BankNotifications.count(app))
    }

    @Test
    fun theSameWordingAtAnotherTime_isANewTransaction() {
        val later = BankNotifications.add(app, kakao, "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_818_400_000L)

        assertTrue(later.added)
        assertEquals(3, BankNotifications.count(app))
    }

    @Test
    fun aRepostOfANotificationBeingSent_isNotStoredAgain() {
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        assertEquals("both are on their way", 2, BankNotifications.pendingCount(app))

        val again = BankNotifications.add(app, kakao, "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_814_800_000L)

        assertFalse(again.added)
        drainUntil { done != null }
        assertEquals(2, waiting())
    }

    /** Forwarding that fails for weeks (logged out, no network) must not grow without end. */
    @Test
    fun notificationsThatCannotBeSent_stopPilingUpAtTheLimit() {
        BankNotifications.clear(app)
        repeat(BankNotifications.MAX_UNSENT_ITEMS + 5) {
            BankNotifications.add(app, kakao, "카카오뱅크", "출금 ${it + 1}원", "입출금통장(4321)", 1_797_814_800_000L + it)
        }

        val stored = BankNotifications.getAll(app)
        assertEquals(BankNotifications.MAX_UNSENT_ITEMS, stored.size)
        assertEquals("the oldest made room", "출금 6원", stored.first().title)
        assertEquals("출금 ${BankNotifications.MAX_UNSENT_ITEMS + 5}원", stored.last().title)
    }

    @Test
    fun aFailedBatch_plusNewOnes_staysWithinTheLimit() {
        BankNotifications.clear(app)
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        repeat(BankNotifications.MAX_UNSENT_ITEMS) {
            BankNotifications.add(app, kakao, "카카오뱅크", "출금 ${it + 1}원", "입출금통장(4321)", 1_797_814_800_000L + it)
        }
        assertFalse(forward())
        assertEquals(BankNotifications.MAX_UNSENT_ITEMS, BankNotifications.pendingCount(app))

        repeat(3) {
            BankNotifications.add(app, kakao, "카카오뱅크", "새 출금 ${it + 1}원", "입출금통장(4321)", 1_797_900_000_000L + it)
        }
        assertFalse(forward())

        assertEquals(BankNotifications.MAX_UNSENT_ITEMS, waiting())
        val kept = BankNotifications.getPending(app)
        assertEquals("새 출금 3원", kept.last().title)
        assertEquals("출금 4원", kept.first().title)
    }

    /**
     * Logging out clears what is waiting. A send that was out at that moment and failed
     * used to put its notifications back, to be forwarded under whoever logs in next.
     */
    @Test
    fun clearingDuringAFailingSend_staysCleared() {
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        drainUntil { fake.requested("POST", outside) }

        BankNotifications.clear(app)
        drainUntil { done != null }

        assertEquals(0, waiting())
        assertEquals(0, BankNotifications.rejectedCount(app))
    }

    @Test
    fun clearingDuringARejectedSend_staysCleared() {
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":400,"message":"지원하지 않는 형식입니다."}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        drainUntil { fake.requested("POST", outside) }

        BankNotifications.clear(app)
        drainUntil { done != null }

        assertEquals(0, waiting())
        assertEquals("nothing of the old account is left for review either", 0, BankNotifications.rejectedCount(app))
    }

    /**
     * A notification the user sends again from the unsupported list while another send is
     * out joins the waiting ones. The send that was out used to overwrite them with its own
     * result, and the notification was gone from both lists.
     */
    @Test
    fun aRejectedNotificationResentDuringAnotherSend_isNotLost() {
        fake.custom[outside] = """{"code":400,"message":"지원하지 않는 형식입니다."}"""
        assertTrue(forward())
        val rejected = BankNotifications.getRejected(app)
        assertEquals(2, rejected.size)

        BankNotifications.add(app, kakao, "카카오뱅크", "출금 7,000원", "입출금통장(4321) → 서점베타", 1_797_815_000_000L)
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":1}}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        drainUntil { fake.count("POST", outside) == 2 }

        assertFalse("the other send is still out", BankNotifications.resendRejectedByIds(app, rejected.map { it.id }.toSet()))
        drainUntil { done != null }

        assertEquals(true, done)
        assertEquals("out of the unsupported list", 0, BankNotifications.rejectedCount(app))
        assertEquals(listOf("입금 10,000원", "출금 3,000원"), BankNotifications.getPending(app).map { it.title })
    }

    /** A notification deleted in the list while a send is out and failing does not come back. */
    @Test
    fun deletingAWaitingNotificationDuringAFailingSend_staysDeleted() {
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        drainUntil { fake.requested("POST", outside) }

        val first = BankNotifications.getUnsent(app).first()
        assertEquals("입금 10,000원", first.title)
        assertTrue(BankNotifications.remove(app, first))
        drainUntil { done != null }

        assertEquals(listOf("출금 3,000원"), BankNotifications.getUnsent(app).map { it.title })
        assertFalse("already gone", BankNotifications.remove(app, first))
    }

    @Test
    fun accepted_clearsTheNotifications() {
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""

        assertTrue(forward())

        assertEquals(0, waiting())
        assertEquals(0, BankNotifications.rejectedCount(app))
        val body = fake.body("POST", outside)!!
        assertTrue(body, body.contains("section_id=s1"))
        assertTrue(body, body.contains("입금 10,000원"))
    }

    @Test
    fun unsupportedFormat_movesThemToTheRejectedList() {
        fake.custom[outside] = """{"code":400,"message":"지원하지 않는 형식입니다."}"""

        forward()

        assertEquals(0, waiting())
        assertEquals(2, BankNotifications.rejectedCount(app))
    }

    @Test
    fun quotaUsedUp_keepsThemForTheNextTry() {
        // Not a verdict on the notifications: the same bytes are accepted once the quota is back.
        fake.custom[outside] = """{"code":402,"message":"api quota"}"""

        assertFalse(forward())

        assertEquals(2, BankNotifications.pendingCount(app))
        assertEquals(0, BankNotifications.rejectedCount(app))
    }

    @Test
    fun revokedToken_keepsThemForAfterTheLogin() {
        fake.custom[outside] = """{"code":405,"message":"invalid token"}"""

        assertFalse(forward())

        assertEquals(2, BankNotifications.pendingCount(app))
        assertEquals(0, BankNotifications.rejectedCount(app))
    }

    @Test
    fun serverError_keepsThemForTheNextTry() {
        fake.failing += outside

        assertFalse(forward())

        assertEquals(2, BankNotifications.pendingCount(app))
        assertEquals(0, BankNotifications.rejectedCount(app))
    }

    // -------------------- reviewed: repeats, owners, readiness --------------------

    /**
     * Two identical purchases in a row: the second used to be taken for a repost of the first,
     * however much later it came, and was never forwarded.
     */
    @Test
    fun theSameWordingRightAgain_isARepost_butMinutesLater_aSecondTransaction() {
        val last = 1_797_814_860_000L
        val repost = BankNotifications.add(app, kakao, "카카오뱅크", "출금 3,000원", "입출금통장(4321) → 편의점알파", last + 2_000)
        val second = BankNotifications.add(app, kakao, "카카오뱅크", "출금 3,000원", "입출금통장(4321) → 편의점알파", last + 300_000)

        assertFalse(repost.added)
        assertTrue(second.added)
        assertEquals(3, BankNotifications.count(app))
    }

    /** Sent and gone from the phone, then posted again by the system: it went to Whooing twice. */
    @Test
    fun aRepostOfANotificationAlreadySent_isNotSentAgain() {
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""
        assertTrue(forward())

        val again = BankNotifications.add(app, kakao, "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_814_800_000L)

        assertFalse(again.added)
        assertEquals(0, waiting())
    }

    /** Whooing took them but read none: they used to vanish without a word. */
    @Test
    fun acceptedButNoneRead_movesThemToTheUnsupportedList() {
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":0}}"""

        forward()

        assertEquals(0, waiting())
        assertEquals(2, BankNotifications.rejectedCount(app))
    }

    /**
     * The session ended on the server (405) and someone else signed in: the notifications
     * captured for the first user were sent to the second one's ledger.
     */
    @Test
    fun notificationsOfAnotherUser_areNotSentForTheNextOne() {
        seedSession(app, sectionId = "s1", userId = "u2")
        wimple.resetForTest()

        assertFalse(BankNotifications.forwardToWhooing(app))

        assertEquals(0, waiting())
        assertFalse(fake.requested("POST", outside))
    }

    /** Only the notification listener runs (the app not opened since the phone started). */
    @Test
    fun withOnlyTheListenerRunning_theStoredSessionIsEnoughToSend() {
        wimple.resetForTest()
        assertFalse(wimple.isInitializedFinished == true)
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""

        assertTrue(forward())

        assertEquals(0, waiting())
        assertTrue(fake.body("POST", outside)!!.contains("section_id=s1"))
    }

    private fun forwardSetting(on: Boolean, threshold: Int = 5) {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, on)
            .putString(BankNotificationListener.KEY_BANK_NOTI_THRESHOLD, threshold.toString())
            .apply()
    }

    @Test
    fun opening_theApp_withForwardingTurnedOff_sendsNothing() {
        fake.failing += outside
        forward()
        fake.failing.clear()
        val asked = fake.count("POST", outside)
        forwardSetting(on = false)

        BankNotifications.retryIfPending(app)
        AppFlowTestSupport.settle(300)

        assertEquals(asked, fake.count("POST", outside))
        assertEquals(2, waiting())
    }

    /** A full batch that could not go when it filled up (signed out) went only with the next notification. */
    @Test
    fun opening_theApp_sendsAFullBatchThatWaited() {
        forwardSetting(on = true, threshold = 2)
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""

        BankNotifications.retryIfPending(app)
        drainUntil { waiting() == 0 }

        assertTrue(fake.requested("POST", outside))
    }

    @Test
    fun opening_theApp_leavesABatchThatIsNotFullYet() {
        forwardSetting(on = true, threshold = 5)

        BankNotifications.retryIfPending(app)
        AppFlowTestSupport.settle(300)

        assertFalse(fake.requested("POST", outside))
        assertEquals(2, waiting())
    }
}
