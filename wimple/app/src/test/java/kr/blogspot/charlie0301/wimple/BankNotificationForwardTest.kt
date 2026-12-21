package kr.blogspot.charlie0301.wimple

import android.app.Application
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
}
