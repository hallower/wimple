package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.view.View
import android.widget.ListView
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
import org.robolectric.fakes.RoboMenuItem
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * The list of captured notifications that have not reached Whooing yet: what it shows, and
 * what deleting, clearing and "send now" do.
 */
@RunWith(RobolectricTestRunner::class)
class BankNotificationListScreensTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val outside = "api/entries/outside.json"
    private val kakao = "com.kakaobank.channel"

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
        BankNotifications.add(app, kakao, "카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)", 1_797_814_800_000L)
        BankNotifications.add(app, kakao, "카카오뱅크", "출금 3,000원", "입출금통장(4321) → 편의점알파", 1_797_814_860_000L)
    }

    @After
    fun tearDown() {
        BankNotifications.clear(app)
        BankNotifications.clearRejected(app)
        fake.close()
        wimple.resetForTest()
    }

    private fun forward(): Boolean {
        var result: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { result = it })
        drainUntil { result != null }
        return result!!
    }

    private fun waiting() = BankNotifications.count(app) + BankNotifications.pendingCount(app)

    private fun openList(): BankNotificationListActivity =
        Robolectric.buildActivity(BankNotificationListActivity::class.java).setup().get()

    private fun rows(screen: BankNotificationListActivity) = screen.findViewById<ListView>(R.id.notification_list)

    private fun titles(screen: BankNotificationListActivity): List<String> {
        val adapter = rows(screen).adapter
        return (0 until adapter.count).map { (adapter.getItem(it) as BankNotifications.StoredNotification).title }
    }

    private fun confirmLatestDialog() {
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
    }

    /**
     * After a failed send the notifications wait for a retry. The list used to show only the
     * ones never tried, so right after "send failed" it claimed there were none.
     */
    @Test
    fun theList_alsoShowsWhatWaitsForARetry() {
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        assertFalse(forward())
        BankNotifications.add(app, kakao, "카카오뱅크", "출금 7,000원", "입출금통장(4321) → 서점베타", 1_797_815_000_000L)

        val screen = openList()

        assertEquals(listOf("입금 10,000원", "출금 3,000원", "출금 7,000원"), titles(screen))
        assertEquals(View.GONE, screen.findViewById<View>(R.id.empty_view).visibility)
    }

    /**
     * Deleting went by the row's position. When a send moved the notifications between the
     * long press and the OK, another notification was deleted, or none.
     */
    @Test
    fun deletingARow_deletesThatNotification_evenWhenASendMovedThemMeanwhile() {
        val screen = openList()
        val list = rows(screen)
        list.onItemLongClickListener.onItemLongClick(list, null, 1, 1L)

        fake.custom[outside] = """{"code":500,"message":"server"}"""
        assertFalse(forward())
        BankNotifications.add(app, kakao, "카카오뱅크", "출금 7,000원", "입출금통장(4321) → 서점베타", 1_797_815_000_000L)
        confirmLatestDialog()

        assertEquals(listOf("입금 10,000원"), BankNotifications.getPending(app).map { it.title })
        assertEquals(listOf("출금 7,000원"), BankNotifications.getAll(app).map { it.title })
        assertEquals(listOf("입금 10,000원", "출금 7,000원"), titles(screen))
    }

    /**
     * "Clear all" did nothing when only a failed batch was left, and when it did work it also
     * emptied the unsupported list, which has its own "clear all".
     */
    @Test
    fun clearAll_clearsAFailedBatchToo_andLeavesTheUnsupportedList() {
        fake.custom[outside] = """{"code":400,"message":"지원하지 않는 형식입니다."}"""
        assertTrue(forward())
        assertEquals(2, BankNotifications.rejectedCount(app))
        BankNotifications.add(app, kakao, "카카오뱅크", "출금 7,000원", "입출금통장(4321) → 서점베타", 1_797_815_000_000L)
        fake.custom[outside] = """{"code":500,"message":"server"}"""
        assertFalse(forward())
        assertEquals(1, BankNotifications.pendingCount(app))

        val screen = openList()
        screen.onOptionsItemSelected(RoboMenuItem(R.id.menu_clear_all))
        confirmLatestDialog()

        assertEquals(0, waiting())
        assertEquals(emptyList<String>(), titles(screen))
        assertEquals("the unsupported list is not this screen's to clear", 2, BankNotifications.rejectedCount(app))
    }

    /** "Sending…" and then nothing: a send that could not start was never reported. */
    @Test
    fun sendNow_whileAnotherSendIsOut_saysItCouldNotStart() {
        fake.delays[outside] = 600
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""
        var done: Boolean? = null
        assertTrue(BankNotifications.forwardToWhooing(app) { done = it })
        drainUntil { fake.requested("POST", outside) }
        BankNotifications.add(app, kakao, "카카오뱅크", "출금 7,000원", "입출금통장(4321) → 서점베타", 1_797_815_000_000L)

        val screen = openList()
        screen.onOptionsItemSelected(RoboMenuItem(R.id.menu_send_now))

        assertEquals(app.getString(R.string.bank_noti_send_not_started), ShadowToast.getTextOfLatestToast())
        drainUntil { done != null }
        assertEquals("the new one still waits", 1, waiting())
    }

    @Test
    fun sendNow_sendsWhatWaits_andSaysSo() {
        fake.custom[outside] = """{"code":200,"rest_of_api":"180","results":{"cnt":2}}"""
        val screen = openList()

        screen.onOptionsItemSelected(RoboMenuItem(R.id.menu_send_now))
        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.bank_noti_toast_sent) }

        assertEquals(0, waiting())
        assertEquals(emptyList<String>(), titles(screen))
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.empty_view).visibility)
    }
}
