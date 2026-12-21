package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Message
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.model.Section
import kr.blogspot.charlie0301.wimple.model.UserInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowToast

/** Every WimpleImpl callback reaches the screen's handler as the matching [CommandID]. */
@RunWith(RobolectricTestRunner::class)
class WimpleListenerBinderTest {

    private lateinit var app: Application
    private val received = mutableListOf<Message>()
    private lateinit var handler: Handler
    private lateinit var binder: WimpleListenerBinder

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        handler = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                received += Message.obtain(msg)
            }
        }
        binder = WimpleListenerBinder(app, handler)
    }

    private fun last(): Message {
        idleMain()
        return received.last()
    }

    /** A failed temp-token request carries no token; the listener must take that. */
    @Test
    fun aFailedTempTokenRequest_arrivesWithoutAToken_andDoesNotThrow() {
        var seen: Pair<Boolean, String?>? = null
        binder.onAuthTempToken { ok, token -> seen = ok to token }
        val listener: kr.blogspot.charlie0301.wimple.impl.IWimpleResponseListener = binder.buildResponseListener()

        listener.onGetAuthTempToken(false, null)

        assertEquals(false to null, seen)
    }

    @Test
    fun statusEvents_becomeLoginMessages() {
        val status = binder.buildStatusListener()

        status.onLoggedIn(true)
        assertEquals(CommandID.WIMPLE_LOGGIN_SUCCESS, last().what)
        status.onLoggedIn(false)
        assertEquals(CommandID.WIMPLE_LOGGIN_FAILED, last().what)
        status.onLoggedOut()
        assertEquals(CommandID.WIMPLE_LOGGOUT, last().what)
        status.onProfilePictureUpdated()
        assertEquals(CommandID.WIMPLE_PROFILE_PICTURE_UPDATED, last().what)

        val before = received.size
        status.onNetworkConnectionEstablished()
        status.onNetworkConnectionLost()
        idleMain()
        assertEquals("network events send nothing", before, received.size)
    }

    @Test
    fun responses_carryTheirStatusFlag_andPayload() {
        val resp = binder.buildResponseListener()
        val accounts = listOf(Account())
        val sections = listOf(Section())
        val entries = listOf(Entry())
        val items = arrayListOf(Item())

        resp.onGetAllAccountResponseReceived(false, accounts)
        last().let { assertEquals(CommandID.GET_ALL_ACCOUNT_RECEIVED, it.what); assertEquals(0, it.arg1); assertSame(accounts, it.obj) }
        resp.onGetAllSectionResponseReceived(true, sections)
        last().let { assertEquals(CommandID.GET_ALL_SECTION_RECEIVED, it.what); assertEquals(1, it.arg1); assertSame(sections, it.obj) }
        resp.onGetEntriesResponseReceived(true, entries)
        assertEquals(CommandID.GET_ENTRIES_RECEIVED, last().what)
        resp.onGetLatestEntriesResponseReceived(true, entries)
        assertEquals(CommandID.GET_LATEST_ENTRY_RESPONSE_RECEIVED, last().what)
        resp.onMakeEntryResponseReceived(true, "20261221")
        last().let { assertEquals(CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED, it.what); assertEquals("20261221", it.obj) }
        resp.onGetFrequentItemsResponseReceived(true, items)
        assertEquals(CommandID.GET_FREQUENT_ITEMS_RESPONSE_RECEIVED, last().what)
        resp.onGetLatestItemsResponseReceived(true, items)
        assertEquals(CommandID.GET_LATEST_ITEMS_RESPONSE_RECEIVED, last().what)
        resp.onModifyEntryResponseReceived(true, Entry())
        assertEquals(CommandID.GET_MODIFY_ENTRY_RESPONSE_RECEIVED, last().what)
        resp.onGetMonthlyItemsResponseReceived(true, items)
        assertEquals(CommandID.GET_MONTHLY_ITEMS_RESPONSE_RECEIVED, last().what)
        resp.onRemoveEntryResponseReceived(true, "e1")
        last().let { assertEquals(CommandID.REMOVE_ENTRY_RESPONSE_RECEIVED, it.what); assertEquals("e1", it.obj) }
        resp.onRemoveMonthlyItemResponseReceived(false, "m1")
        last().let { assertEquals(CommandID.REMOVE_MONTHLY_ITEMS_RESPONSE_RECEIVED, it.what); assertEquals(0, it.arg1) }
        resp.onGetFinancialStateResponseReceived(true, emptyList())
        assertEquals(CommandID.GET_FINANCIAL_STATE_RESPONSE_RECEIVED, last().what)
        resp.onGetIncomeAndExpenseResponseReceived(true, emptyList())
        assertEquals(CommandID.GET_INCOME_AND_EXPENSE_RESPONSE_RECEIVED, last().what)
        resp.onGetBudgetResponseReceived(true, true, emptyMap())
        last().let { assertEquals(CommandID.GET_BUDGET_RESPONSE_RECEIVED, it.what); assertEquals(1, it.arg1); assertEquals(1, it.arg2) }
        resp.onGetBudgetResponseReceived(false, false, emptyMap())
        last().let { assertEquals(0, it.arg1); assertEquals(0, it.arg2) }
        resp.onPostPaymentsResponseReceived(true)
        last().let { assertEquals(CommandID.POST_PAYMENT_RESPONSE_RECEIVED, it.what); assertEquals(1, it.arg1) }

        val before = received.size
        resp.onGetAuthTempToken(true, "tmp")
        resp.onGetAuthAccessToken(true, emptyMap())
        resp.onPostNewsResponseReceived(true, "n1")
        idleMain()
        assertEquals("auth and news events send nothing", before, received.size)
    }

    @Test
    fun userInfo_success_updatesTheHeader_andFailure_isToldOnTheMainThread() {
        val resp = binder.buildResponseListener()
        val info = UserInfo()

        resp.onGetUserInfoResponseReceived(true, info)
        last().let { assertEquals(CommandID.UPDATE_USER_INFO, it.what); assertSame(info, it.obj) }

        resp.onGetUserInfoResponseReceived(false, info)
        last().let {
            assertEquals(CommandID.TOAST_SHORT, it.what)
            assertEquals(app.getString(R.string.loggin_failed), it.obj)
        }
        assertNull("no Toast from the response thread", ShadowToast.getLatestToast())
    }

    @Test
    fun aReplacedCallback_takesOverFromTheDefault() {
        var seen: Collection<Section>? = null
        binder.onAllSection { _, list -> seen = list }
        val resp = binder.buildResponseListener()
        val sections = listOf(Section())

        resp.onGetAllSectionResponseReceived(true, sections)
        idleMain()

        assertSame(sections, seen)
        assertTrue(received.isEmpty())
    }
}
