package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.app.Application
import android.app.Notification
import android.content.DialogInterface
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.view.menu.MenuBuilder
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.settle
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier
import kr.blogspot.charlie0301.wimple.impl.BankNotifications
import kr.blogspot.charlie0301.wimple.impl.ConfirmBookings
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.OwnerNames
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * The automatic notification entry feature end to end, on a phone without on-device AI (the
 * rule engine, which is deterministic): a bank notification reaches the queue, the review
 * screen classifies it, and the user books, merges, links, hands it to the form or drops it.
 * Whooing is the fake server; learning stores are the real databases.
 */
@RunWith(RobolectricTestRunner::class)
class BankNotificationReviewScreenTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val modelCalls = java.util.concurrent.atomic.AtomicInteger()
    /** Set by a test that classifies with the AI engine (a stubbed model). */
    private var aiAllowed = false

    private val t0 = 1_797_814_800_000L
    private val serverDate = SimpleDateFormat("yyyyMMdd", Locale.US)

    private val cardPkg = "com.hanaskcard.paycla"
    private val kakaoPkg = "com.kakaobank.channel"
    private val mgPkg = "com.smg.spbs"

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        fake.accounts = """{"code":200,"rest_of_api":"196","results":{
            "assets":[
              {"account_id":"x1","type":"account","title":"현금","memo":"","open_date":"20200101","close_date":"29991231","category":""},
              {"account_id":"x356","type":"account","title":"카카오뱅크주4321","memo":"","open_date":"20200101","close_date":"29991231","category":""},
              {"account_id":"x4","type":"account","title":"새마을금고1234","memo":"","open_date":"20200101","close_date":"29991231","category":""}],
            "liabilities":[
              {"account_id":"x34","type":"account","title":"하나카드_하나1*2*","memo":"","open_date":"20200101","close_date":"29991231","category":""}],
            "expenses":[
              {"account_id":"x41","type":"account","title":"식비","memo":"","open_date":"20200101","close_date":"29991231","category":""},
              {"account_id":"x59","type":"account","title":"주거비","memo":"","open_date":"20200101","close_date":"29991231","category":""}]}}"""
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        // A phone without on-device AI: the rule engine classifies, and the model is never asked.
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putString("pref_genaiCachedStatus", GenAiAvailability.Status.UNAVAILABLE.name)
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, true)
            .putStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, setOf(cardPkg, kakaoPkg, mgPkg))
            .apply()
        grantNotificationAccess(true)
        BankNotificationClassifier.environment = BankNotificationClassifier.WimpleEnvironment
        BankNotificationClassifier.modelGateway = { modelCalls.incrementAndGet(); null }
        BankNotificationClassifier.clock = { t0 }
        kr.blogspot.charlie0301.wimple.impl.AiLogConsentManager.resetProcessState()
        ConfirmBookings.resetForTest()
        LocalReviewQueue.clear(app)
        BankNotifications.clear(app)
        AiClassificationLog.clear(app)
        MerchantMappingDBHandler(app).clear()
        ExtractionExampleDBHandler(app).clear()
        PreferenceManager.getDefaultSharedPreferences(app).edit().remove("pref_ownerNames").apply()
    }

    @After
    fun tearDown() {
        if (!aiAllowed) assertEquals("the rule engine never calls the model", 0, modelCalls.get())
        LocalReviewQueue.clear(app)
        BankNotifications.clear(app)
        ConfirmBookings.resetForTest()
        BankNotificationClassifier.modelGateway = { null }
        BankNotificationClassifier.clock = { System.currentTimeMillis() }
        fake.close()
        wimple.resetForTest()
    }

    // -------------------- fixtures --------------------

    private fun grantNotificationAccess(granted: Boolean) {
        Settings.Secure.putString(
            app.contentResolver, "enabled_notification_listeners",
            if (granted) "${app.packageName}/${BankNotificationListener::class.java.name}" else ""
        )
    }

    /** A completed launch: session initialised, accounts cached, main screen gone again. */
    private fun initSession() {
        val warm = Robolectric.buildActivity(WimpleActivity::class.java).setup()
        drainUntil { wimple.isInitializedFinished && wimple.cachedAccounts.any { it.id == "x34" } }
        warm.pause().stop().destroy()
        idleMain()
    }

    private fun cardNoti(merchant: String, amount: String, time: Long = t0): LocalReviewQueue.ReviewItem {
        LocalReviewQueue.add(app, cardPkg, "하나카드", "(결제) ${amount}원",
            "$merchant / 신용(일시불,1*2*) / 12.21 07:36 / 누적이용금액 1,234,567원", time)
        return LocalReviewQueue.getAll(app).last()
    }

    private fun kakaoIn(amount: String, time: Long = t0): LocalReviewQueue.ReviewItem {
        LocalReviewQueue.add(app, kakaoPkg, "카카오뱅크", "입금 ${amount}원",
            "홍길동 → 입출금통장(4321)\n잔액 45,904원", time)
        return LocalReviewQueue.getAll(app).last()
    }

    private fun mgOut(amount: String, time: Long = t0): LocalReviewQueue.ReviewItem {
        LocalReviewQueue.add(app, mgPkg, "MG새마을금고", "MG새마을금고",
            "[출금] ${amount}원 1234-56-78****-9 잔액 59,115원 12/21 09:37 홍길동", time)
        return LocalReviewQueue.getAll(app).last()
    }

    /** The user confirmed [merchant] on 식비/하나카드 [times] times before. */
    private fun learned(merchant: String, times: Int = 2) {
        val db = MerchantMappingDBHandler(app)
        repeat(times) { db.upsert(merchant, "expense", "expenses", "x41", "liabilities", "x34") }
    }

    private fun launchReview(): BankNotificationReviewActivity {
        val activity = Robolectric.buildActivity(BankNotificationReviewActivity::class.java).setup().get()
        idleMain()
        return activity
    }

    private fun BankNotificationReviewActivity.list() = findViewById<ListView>(R.id.review_list)
    private fun BankNotificationReviewActivity.emptyView() = findViewById<TextView>(R.id.empty_view)

    /** The row bound for the queue item at [position], as the list would draw it now. */
    private fun BankNotificationReviewActivity.row(position: Int = 0): View =
        list().adapter.getView(position, null, list())

    private fun View.text(id: Int) = findViewById<TextView>(id).text.toString()
    private fun View.visible(id: Int) = findViewById<View>(id).visibility == View.VISIBLE
    private fun View.tap(id: Int) {
        findViewById<View>(id).performClick()
        idleMain()
    }

    private fun BankNotificationReviewActivity.waitClassified(count: Int = 1) {
        drainUntil { LocalReviewQueue.getAll(app).size == count && LocalReviewQueue.getAll(app).all { it.classificationJson != null } }
        idleMain()
    }

    private fun latestDialog(): AlertDialog = ShadowDialog.getLatestDialog() as AlertDialog

    private fun AlertDialog.press(which: Int) {
        getButton(which).performClick()
        idleMain()
    }

    private fun findListView(root: View): ListView? {
        if (root is ListView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findListView(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun optionsMenu(activity: BankNotificationReviewActivity) =
        MenuBuilder(activity).also { activity.onCreateOptionsMenu(it) }

    private fun postedEntryBody(index: Int = 0): String {
        val i = fake.paths.indices.filter { fake.methods[it] == "POST" && fake.paths[it].removePrefix("/").startsWith("api/entries/latest.json_array") }[index]
        return java.net.URLDecoder.decode(fake.bodies[i], "UTF-8")
    }

    // -------------------- reaching the screen --------------------

    @Test
    fun openedWithoutASession_goesThroughTheNormalStart() {
        // Restored from Recents after the process died: nothing is cached.
        val controller: ActivityController<BankNotificationReviewActivity> =
            Robolectric.buildActivity(BankNotificationReviewActivity::class.java).create()
        val activity = controller.get()

        assertTrue(activity.isFinishing)
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(SplashScreenActivity::class.java.name, next.component?.className)
    }

    @Test
    fun emptyQueue_explainsWhyNothingArrives() {
        initSession()

        // No bank app is watched.
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, emptySet()).apply()
        var activity = launchReview()
        assertEquals(View.VISIBLE, activity.emptyView().visibility)
        assertEquals(app.getString(R.string.bank_noti_review_empty_no_apps), activity.emptyView().text.toString())
        activity.emptyView().performClick()
        assertEquals(BankAppPickerActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)

        // Notification access was revoked in the system settings.
        grantNotificationAccess(false)
        activity = launchReview()
        assertEquals(app.getString(R.string.bank_noti_review_empty_no_access), activity.emptyView().text.toString())

        // Everything set up, simply nothing to review.
        grantNotificationAccess(true)
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, setOf(cardPkg)).apply()
        activity = launchReview()
        assertEquals(app.getString(R.string.bank_noti_review_empty), activity.emptyView().text.toString())
        assertFalse(activity.emptyView().isClickable)
        assertEquals(View.GONE, activity.list().visibility)
    }

    @Test
    fun forwardingAndReviewBothOn_showsTheDualUseBanner() {
        initSession()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, true).apply()

        val activity = launchReview()

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dual_use_banner).visibility)
    }

    // -------------------- the listener feeds the queue --------------------

    private fun post(service: BankNotificationListener, pkg: String, title: String, text: String, time: Long = t0,
                     groupSummary: Boolean = false) {
        val notification = Notification.Builder(app, "ch")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .apply { if (groupSummary) setGroup("g").setGroupSummary(true) }
            .build()
        @Suppress("DEPRECATION")
        val sbn = StatusBarNotification(pkg, pkg, 1, null, 1000, 0, 0, notification, Process.myUserHandle(), time)
        service.onNotificationPosted(sbn)
    }

    @Test
    fun aBankNotification_isQueuedForReview_butPromotionsAreNot() {
        val service = Robolectric.buildService(BankNotificationListener::class.java).create().get()

        // Bidi isolation marks and full-width digits, as One UI and Pixel deliver them.
        post(service, kakaoPkg, "\u2068입금 １０,０００원\u2069", "홍길동 → 입출금통장(4321)\n잔액 45,904원")
        drainUntil { LocalReviewQueue.count(app) == 1 }
        val row = LocalReviewQueue.getAll(app).single()
        assertEquals("입금 10,000원", row.title)
        assertEquals(kakaoPkg, row.packageName)
        assertEquals(t0, row.time)

        post(service, kakaoPkg, "(광고) 적금 특판", "최고 연 5.0% 적립식 특판, 10,000원부터 가입")
        post(service, cardPkg, "결제 예정 금액 안내", "12월 결제 예정 금액 123,000원입니다.")
        post(service, "com.other.app", "입금 10,000원", "지켜보지 않는 앱의 알림")
        settle(300)
        assertEquals("only the transaction from a watched app is queued", 1, LocalReviewQueue.count(app))
        assertEquals("forwarding is off: nothing stored for Whooing", 0, BankNotifications.count(app))

        // The same notification reposted by the system (panel collapse) is not queued twice.
        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원")
        settle(300)
        assertEquals(1, LocalReviewQueue.count(app))
    }

    @Test
    fun aRepost_afterAnotherNotificationArrived_isStillNotQueuedTwice() {
        val service = Robolectric.buildService(BankNotificationListener::class.java).create().get()
        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원", t0)
        post(service, mgPkg, "MG새마을금고", "[출금] 10,000원 1234-56-78****-9 잔액 59,115원 12/21 09:37 홍길동", t0 + 3_000)
        drainUntil { LocalReviewQueue.count(app) == 2 }

        // The system reposts the first notification (same post time) after the second came in.
        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원", t0)
        settle(300)
        assertEquals(2, LocalReviewQueue.count(app))

        // A genuinely new, identical-looking transaction later is queued.
        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원", t0 + 600_000)
        drainUntil { LocalReviewQueue.count(app) == 3 }
    }

    /** A group's summary repeats its members, which are captured themselves. */
    @Test
    fun aGroupSummary_isNeitherQueuedNorForwarded() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, true)
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_TOAST, false)
            .apply()
        val service = Robolectric.buildService(BankNotificationListener::class.java).create().get()

        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원", groupSummary = true)
        settle(300)

        assertEquals(0, LocalReviewQueue.count(app))
        assertEquals(0, BankNotifications.count(app))
    }

    /** Sign-in and verification codes used to be forwarded to Whooing with everything else. */
    @Test
    fun aVerificationCode_isNotForwarded() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, true)
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_TOAST, false)
            .apply()
        val service = Robolectric.buildService(BankNotificationListener::class.java).create().get()

        post(service, kakaoPkg, "본인확인", "인증번호 [482913]을 입력해 주세요. 타인에게 알려주지 마세요.")
        settle(300)
        assertEquals(0, BankNotifications.count(app))

        post(service, kakaoPkg, "출금 3,000원", "입출금통장(4321) → 편의점알파", t0 + 60_000)
        drainUntil { BankNotifications.count(app) == 1 }
    }

    @Test
    fun withForwardingOnToo_theNotificationIsStoredForWhooingAsWell() {
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, true)
            .putBoolean(BankNotificationListener.KEY_BANK_NOTI_TOAST, false)
            .apply()
        val service = Robolectric.buildService(BankNotificationListener::class.java).create().get()

        post(service, kakaoPkg, "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원")
        drainUntil { LocalReviewQueue.count(app) == 1 && BankNotifications.count(app) == 1 }

        // Forwarding keeps capturing what the review queue filters out.
        post(service, cardPkg, "결제 예정 금액 안내", "12월 결제 예정 금액 123,000원입니다.")
        settle(300)
        assertEquals(1, LocalReviewQueue.count(app))
        assertEquals(2, BankNotifications.count(app))
    }

    // -------------------- classification and one-tap confirm --------------------

    @Test
    fun aLearnedMerchant_isReadyToConfirm_andConfirmBooksTheEntry() {
        initSession()
        learned("편의점알파")
        val item = cardNoti("편의점알파", "3,500")

        val activity = launchReview()
        activity.waitClassified()

        val row = activity.row()
        assertEquals(app.getString(R.string.bank_noti_review_state_ready), row.text(R.id.state_badge))
        assertTrue(row.text(R.id.extracted_line), row.text(R.id.extracted_line).startsWith("편의점알파"))
        val pair = row.text(R.id.account_pair_line)
        assertTrue(pair, pair.contains("식비") && pair.contains("하나카드_하나1*2*"))
        assertTrue(row.visible(R.id.btn_confirm))
        assertFalse(row.visible(R.id.btn_confirm_as_is))
        assertFalse(row.visible(R.id.btn_retry))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.classification_notice).visibility)

        row.tap(R.id.btn_confirm)
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        val body = postedEntryBody()
        assertTrue(body, body.contains("\"item\":\"편의점알파\""))
        assertTrue(body, body.contains("\"l_account_id\":\"x41\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x34\""))
        assertTrue(body, body.contains("\"money\":3500"))
        assertTrue(body, body.contains("\"entry_date\":${serverDate.format(item.time)}"))

        drainUntil { LocalReviewQueue.count(app) == 0 }
        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.bank_noti_review_confirm_success_format, "편의점알파") }
        assertEquals(View.VISIBLE, activity.emptyView().visibility)
        assertEquals("the confirmation is learned again", 3, MerchantMappingDBHandler(app).find("편의점알파", "expense")!!.hitCount)
        assertEquals("the accepted extraction becomes an example", 1, ExtractionExampleDBHandler(app).count())
        assertFalse(ConfirmBookings.isInFlight(item.id))
    }

    @Test
    fun aFailedConfirm_keepsTheRow_andOffersConfirmAgain() {
        initSession()
        learned("편의점알파")
        val item = cardNoti("편의점알파", "3,500")
        fake.failing += "api/entries/latest.json_array"

        val activity = launchReview()
        activity.waitClassified()
        fake.delayMs = 1500
        activity.row().tap(R.id.btn_confirm)

        // While the request is out the row says so and offers nothing.
        val sending = activity.row()
        assertEquals(app.getString(R.string.bank_noti_review_state_booking), sending.text(R.id.state_badge))
        assertFalse(sending.visible(R.id.btn_confirm))
        assertFalse(sending.visible(R.id.btn_dismiss))

        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.bank_noti_review_confirm_failed) }
        assertEquals(1, LocalReviewQueue.count(app))
        val stored = LocalReviewQueue.find(app, item.id)!!
        assertNull(stored.bookingAt)
        assertFalse(ConfirmBookings.isInFlight(item.id))
        val row = activity.row()
        assertTrue(row.visible(R.id.btn_confirm))
        assertEquals(app.getString(R.string.bank_noti_review_state_ready), row.text(R.id.state_badge))
        assertEquals("a failed booking teaches nothing", 2, MerchantMappingDBHandler(app).find("편의점알파", "expense")!!.hitCount)
    }

    /**
     * The confirm reached Whooing but its answer was lost. The row used to go back to a plain
     * [확정]; confirming again booked the purchase twice. It now asks the user to check.
     */
    @Test
    fun aConfirmWhoseAnswerIsLost_asksToCheck_insteadOfOfferingAPlainConfirm() {
        initSession()
        learned("편의점알파")
        val item = cardNoti("편의점알파", "3,500")
        fake.dropOnce += "api/entries/latest.json_array"

        val activity = launchReview()
        activity.waitClassified()
        activity.row().tap(R.id.btn_confirm)

        drainUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.bank_noti_review_confirm_unknown) }
        assertEquals(1, fake.count("POST", "api/entries/latest.json_array"))
        val stored = LocalReviewQueue.find(app, item.id)!!
        assertNotNull("the booking mark stays", stored.bookingAt)
        assertEquals(ConfirmBookings.State.UNKNOWN, ConfirmBookings.stateOf(stored))
        assertEquals(app.getString(R.string.bank_noti_review_state_booking_unknown), activity.row().text(R.id.state_badge))
        assertEquals("nothing learned from an unknown outcome", 2, MerchantMappingDBHandler(app).find("편의점알파", "expense")!!.hitCount)
    }

    @Test
    fun aMerchantConfirmedOnce_needsAReview_thenBooksAsIs() {
        initSession()
        learned("편의점알파", times = 1)
        cardNoti("편의점알파", "3,500")

        val activity = launchReview()
        activity.waitClassified()

        val row = activity.row()
        assertEquals(app.getString(R.string.bank_noti_review_state_ambiguous), row.text(R.id.state_badge))
        assertFalse(row.visible(R.id.btn_confirm))
        assertTrue(row.visible(R.id.btn_confirm_as_is))

        row.tap(R.id.btn_confirm_as_is)
        val dialog = latestDialog()
        assertTrue(dialog.isShowing)
        dialog.press(DialogInterface.BUTTON_POSITIVE)

        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        drainUntil { LocalReviewQueue.count(app) == 0 }
        assertEquals(2, MerchantMappingDBHandler(app).find("편의점알파", "expense")!!.hitCount)
    }

    @Test
    fun confirmAll_booksEveryReadyRow_andLeavesTheOthers() {
        initSession()
        learned("편의점알파")
        learned("분식집베타")
        cardNoti("편의점알파", "3,500", t0)
        cardNoti("분식집베타", "7,000", t0 + 60_000)
        cardNoti("미지의가게", "12,000", t0 + 120_000)

        val activity = launchReview()
        activity.waitClassified(3)
        assertTrue(activity.onOptionsItemSelected(optionsMenu(activity).findItem(R.id.menu_confirm_all_ready)))

        drainUntil { fake.count("POST", "api/entries/latest.json_array") == 2 }
        drainUntil { LocalReviewQueue.count(app) == 1 }
        val items = (0 until 2).map { postedEntryBody(it) }
        assertTrue(items.any { it.contains("\"item\":\"편의점알파\"") })
        assertTrue(items.any { it.contains("\"item\":\"분식집베타\"") })
        assertEquals("미지의가게", BankNotificationClassifier.Result.fromJson(LocalReviewQueue.getAll(app).single().classificationJson)!!.merchant)
        assertEquals(1, activity.list().adapter.count)
    }

    @Test
    fun anUnknownMerchant_hasNoOneTapConfirm_andHandsTheFormWhatItKnows() {
        initSession()
        val item = cardNoti("미지의가게", "12,000")

        val activity = launchReview()
        activity.waitClassified()

        val row = activity.row()
        assertFalse(row.visible(R.id.btn_confirm))
        assertFalse(row.visible(R.id.btn_confirm_as_is))
        assertTrue(row.visible(R.id.btn_manual_entry))
        assertTrue(row.visible(R.id.btn_dismiss))

        row.tap(R.id.btn_manual_entry)
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(WimpleActivity::class.java.name, next.component?.className)
        assertEquals(R.id.menu_transaction_insert, next.getIntExtra(WimpleActivity.EXTRA_OPEN_MENU, 0))
        assertEquals(item.id, next.getStringExtra(WimpleActivity.EXTRA_REVIEW_ITEM_ID))
        assertEquals(12000.0, next.getDoubleExtra(WimpleActivity.EXTRA_PREFILL_AMOUNT, 0.0), 0.0)
        assertEquals("미지의가게", next.getStringExtra(WimpleActivity.EXTRA_PREFILL_TITLE))
        assertEquals(item.time, next.getLongExtra(WimpleActivity.EXTRA_PREFILL_DATE, 0L))
        assertEquals(item.text, next.getStringExtra(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TEXT))
        assertEquals("(결제) 12,000원", next.getStringExtra(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TITLE))
    }

    @Test
    fun manualEntryFromTheQueue_booksLearnsAndRemovesTheRow() {
        initSession()
        val item = cardNoti("미지의가게", "12,000")
        val review = launchReview()
        review.waitClassified()
        review.row().tap(R.id.btn_manual_entry)
        val intent = shadowOf(review).nextStartedActivity

        val activity = Robolectric.buildActivity(WimpleActivity::class.java, intent).setup().get()
        drainUntil { activity.findViewById<EditText>(R.id.insert_entry_title).text.toString() == "미지의가게" }
        assertEquals("12,000", activity.findViewById<EditText>(R.id.insert_amount).text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.review_notification_panel).visibility)
        // The card side came from the notification; the user picks the category by hand.
        drainUntil { activity.findViewById<TextView>(R.id.insert_category_right_title).text.toString() == "하나카드_하나1*2*" }
        val left = activity.findViewById<android.widget.ExpandableListView>(R.id.insert_category_left)
        // Flat positions with every group expanded: assets, 현금, 카카오뱅크주4321, 새마을금고1234,
        // liabilities, 하나카드_하나1*2*, capital, expenses, 식비, 주거비.
        left.performItemClick(left, 8, 8L)
        idleMain()
        assertEquals("식비", activity.findViewById<TextView>(R.id.insert_category_left_title).text.toString())

        activity.findViewById<View>(R.id.btn_submit).performClick()
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        val body = postedEntryBody()
        assertTrue(body, body.contains("\"item\":\"미지의가게\""))
        assertTrue(body, body.contains("\"l_account_id\":\"x41\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x34\""))
        assertTrue(body, body.contains("\"entry_date\":${serverDate.format(item.time)}"))

        drainUntil { LocalReviewQueue.count(app) == 0 }
        val mapping = MerchantMappingDBHandler(app).find("미지의가게", "expense")
        assertNotNull("the user's choice is learned for the next notification", mapping)
        assertEquals("x41", mapping!!.lAccountId)
        assertEquals("x34", mapping.rAccountId)
        assertEquals(1, ExtractionExampleDBHandler(app).count())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.review_notification_panel).visibility)
    }

    @Test
    fun dismissAndClearAll_dropRowsWithoutBooking() {
        initSession()
        cardNoti("미지의가게", "12,000", t0)
        cardNoti("다른가게", "5,000", t0 + 60_000)
        cardNoti("또다른가게", "6,000", t0 + 120_000)

        val activity = launchReview()
        activity.waitClassified(3)

        activity.row(0).tap(R.id.btn_dismiss)
        assertEquals(2, LocalReviewQueue.count(app))
        assertEquals(2, activity.list().adapter.count)

        assertTrue(activity.onOptionsItemSelected(optionsMenu(activity).findItem(R.id.menu_clear_all)))
        latestDialog().press(DialogInterface.BUTTON_NEGATIVE)
        assertEquals("cancel keeps the rows", 2, LocalReviewQueue.count(app))
        assertTrue(activity.onOptionsItemSelected(optionsMenu(activity).findItem(R.id.menu_clear_all)))
        latestDialog().press(DialogInterface.BUTTON_POSITIVE)
        assertEquals(0, LocalReviewQueue.count(app))
        assertEquals(View.VISIBLE, activity.emptyView().visibility)
        assertFalse(fake.requested("POST", "api/entries/latest.json_array"))
    }

    @Test
    fun retry_classifiesAFailedRowAgain() {
        initSession()
        learned("편의점알파")
        val item = cardNoti("편의점알파", "3,500")
        LocalReviewQueue.setClassification(app, item.id,
            BankNotificationClassifier.Result(state = BankNotificationClassifier.State.ERROR).toJson())

        val activity = launchReview()
        idleMain()
        val row = activity.row()
        assertEquals(app.getString(R.string.bank_noti_review_state_error), row.text(R.id.state_badge))
        assertTrue(row.visible(R.id.btn_retry))
        assertFalse(row.visible(R.id.btn_confirm))

        row.tap(R.id.btn_retry)
        drainUntil {
            BankNotificationClassifier.Result.fromJson(LocalReviewQueue.find(app, item.id)?.classificationJson)?.state ==
                BankNotificationClassifier.State.READY
        }
        idleMain()
        assertTrue(activity.row().visible(R.id.btn_confirm))
    }

    @Test
    fun aNotificationArrivingWhileTheScreenIsOpen_isListedAndClassified() {
        initSession()
        learned("편의점알파")
        val activity = launchReview()
        assertEquals(View.VISIBLE, activity.emptyView().visibility)

        cardNoti("편의점알파", "3,500")
        activity.waitClassified()

        assertEquals(View.GONE, activity.emptyView().visibility)
        assertEquals(1, activity.list().adapter.count)
        assertEquals(app.getString(R.string.bank_noti_review_state_ready), activity.row().text(R.id.state_badge))
    }

    @Test
    fun aNotificationArrivingDuringAPass_isClassifiedWhenThePassEnds() {
        // An AI phone whose model takes its time: the pass is still on the first row when
        // the second notification arrives.
        aiAllowed = true
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putString("pref_genaiCachedStatus", GenAiAvailability.Status.AVAILABLE.name).apply()
        val modelGate = java.util.concurrent.CountDownLatch(1)
        BankNotificationClassifier.modelGateway = { prompt ->
            modelCalls.incrementAndGet()
            modelGate.await(5, java.util.concurrent.TimeUnit.SECONDS)
            val merchant = listOf("편의점알파", "분식집베타").first { prompt.contains(it) }
            val amount = if (merchant == "편의점알파") 3500 else 7000
            """{"kind":"지출","merchant":"$merchant","amount":$amount}"""
        }
        initSession()
        learned("편의점알파")
        learned("분식집베타")
        cardNoti("편의점알파", "3,500", t0)

        val activity = launchReview()
        drainUntil { modelCalls.get() == 1 }
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.classification_notice).visibility)
        cardNoti("분식집베타", "7,000", t0 + 60_000)
        idleMain()
        assertEquals(2, activity.list().adapter.count)
        modelGate.countDown()

        activity.waitClassified(2)
        assertEquals(app.getString(R.string.bank_noti_review_state_ready), activity.row(0).text(R.id.state_badge))
        assertEquals(app.getString(R.string.bank_noti_review_state_ready), activity.row(1).text(R.id.state_badge))
        assertEquals(2, modelCalls.get())
        drainUntil { activity.findViewById<View>(R.id.classification_notice).visibility == View.GONE }
    }

    /** Hundreds of notifications nobody looked at: the queue made room, and the screen says so once. */
    @Test
    fun rowsDroppedForRoom_areMentionedOnce_whenTheScreenOpens() {
        initSession()
        repeat(LocalReviewQueue.MAX_ITEMS + 2) {
            LocalReviewQueue.add(app, cardPkg, "하나카드", "", "홍보 ${it}번", t0 + it)
        }

        val controller = Robolectric.buildActivity(BankNotificationReviewActivity::class.java).setup()
        idleMain()

        assertEquals(
            app.getString(R.string.bank_noti_review_queue_trimmed, 2),
            ShadowToast.getTextOfLatestToast()
        )
        assertEquals(LocalReviewQueue.MAX_ITEMS, controller.get().list().adapter.count)

        ShadowToast.reset()
        controller.pause().resume()
        idleMain()
        assertNull("said once, not on every return", ShadowToast.getLatestToast())
    }

    @Test
    fun afterWeeksOfFailures_theScreenAsksToSendTheLog_once() {
        initSession()
        val day = 24L * 3600 * 1000
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putLong("pref_aiLogConsent_firstUseMs", System.currentTimeMillis() - 15 * day).apply()
        repeat(30) {
            AiClassificationLog.record(app, AiClassificationLog.Entry(
                timestamp = t0 + it, packageName = cardPkg, appLabel = "하나카드", notiTitle = "", notiText = "text",
                stages = emptyList(), resultJson = """{"state":"ERROR","engine":"rule"}""", durationMs = 1
            ))
        }

        val controller = Robolectric.buildActivity(BankNotificationReviewActivity::class.java).setup()
        drainUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        val dialog = latestDialog()
        assertEquals(app.getString(R.string.ai_log_consent_agree), dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        dialog.press(DialogInterface.BUTTON_NEGATIVE)
        assertTrue(PreferenceManager.getDefaultSharedPreferences(app).getBoolean("pref_aiLogConsent_neverAsk", false))

        // Coming back does not ask again.
        controller.pause().resume()
        settle(300)
        assertFalse(ShadowDialog.getLatestDialog().isShowing)
    }

    // -------------------- transfers and monthly items --------------------

    @Test
    fun theTwoLegsOfATransfer_mergeIntoOneBooking() {
        initSession()
        kakaoIn("10,000", t0)
        mgOut("10,000", t0 + 3_000)

        val activity = launchReview()
        activity.waitClassified(2)

        val inRow = activity.row(0)
        val outRow = activity.row(1)
        for (row in listOf(inRow, outRow)) {
            assertTrue(row.visible(R.id.layout_paired_transfer))
            assertFalse("a transfer leg is never booked on its own", row.visible(R.id.btn_confirm))
            assertFalse(row.visible(R.id.btn_confirm_as_is))
        }

        outRow.tap(R.id.btn_merge_transfer)
        val dialog = latestDialog()
        assertEquals(app.getString(R.string.bank_noti_review_merge_transfer_action_confirm),
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        dialog.press(DialogInterface.BUTTON_POSITIVE)

        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        drainUntil { LocalReviewQueue.count(app) == 0 }
        assertEquals("one entry for the two legs", 1, fake.count("POST", "api/entries/latest.json_array"))
        val body = postedEntryBody()
        assertTrue(body, body.contains("\"l_account_id\":\"x356\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x4\""))
        assertTrue(body, body.contains("\"money\":10000"))
        assertEquals(View.VISIBLE, activity.emptyView().visibility)
        assertTrue("the name on both legs is the user's own", OwnerNames.isOwner(app, "홍길동"))
        assertNull("a transfer teaches no merchant", MerchantMappingDBHandler(app).find("홍길동", "transfer"))
    }

    @Test
    fun linkingToAMonthlyItem_makesTheRowReady_withTheItemsAccounts() {
        fake.monthlyItems = """{"code":200,"rest_of_api":"192","results":{"slot1":[
            {"item_id":"m1","l_account":"expenses","l_account_id":"x59","r_account":"assets","r_account_id":"x4","item":"월세","money":"500000","due_date":"20270105"}]}}"""
        initSession()
        wimple.getMonthlyItems(true)
        drainUntil { wimple.monthlyItemDBHandler.allItems.isNotEmpty() }
        val item = mgOut("30,000")

        val activity = launchReview()
        activity.waitClassified()
        assertFalse(activity.row().visible(R.id.btn_confirm))

        activity.row().tap(R.id.btn_monthly_link)
        val picker = latestDialog()
        val choices = findListView(picker.window!!.decorView)!!
        assertEquals(1, choices.adapter.count)
        choices.performItemClick(choices, 0, 0L)
        idleMain()

        val stored = BankNotificationClassifier.Result.fromJson(LocalReviewQueue.find(app, item.id)!!.classificationJson)!!
        assertEquals(BankNotificationClassifier.State.READY, stored.state)
        assertEquals(BankNotificationReviewActivity.REASON_USER_MONTHLY_LINK, stored.reason)
        assertEquals("월세", stored.merchant)
        assertEquals(30000.0, stored.amount!!, 0.0)
        val row = activity.row()
        assertTrue(row.visible(R.id.btn_confirm))
        val pair = row.text(R.id.account_pair_line)
        assertTrue(pair, pair.contains("주거비") && pair.contains("새마을금고1234"))

        row.tap(R.id.btn_confirm)
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        val body = postedEntryBody()
        assertTrue(body, body.contains("\"item\":\"월세\""))
        assertTrue(body, body.contains("\"l_account_id\":\"x59\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x4\""))
        assertTrue(body, body.contains("\"money\":30000"))
        drainUntil { LocalReviewQueue.count(app) == 0 }
    }

    // t0 is 2026-12-21. 적금 moves money between the two banks; 월세 is an expense.
    private fun transferWithMonthlyItems(savingsDue: String): BankNotificationReviewActivity {
        fake.monthlyItems = """{"code":200,"rest_of_api":"192","results":{"slot1":[
            {"item_id":"m1","l_account":"assets","l_account_id":"x356","r_account":"assets","r_account_id":"x4","item":"적금","money":"10000","due_date":"$savingsDue"},
            {"item_id":"m2","l_account":"expenses","l_account_id":"x59","r_account":"assets","r_account_id":"x4","item":"월세","money":"500000","due_date":"20270105"}]}}"""
        initSession()
        wimple.getMonthlyItems(true)
        drainUntil { wimple.monthlyItemDBHandler.allItems.size == 2 }
        kakaoIn("10,000", t0)
        mgOut("10,000", t0 + 3_000)
        return launchReview().also { it.waitClassified(2) }
    }

    private fun pickMonthly(name: String) {
        val list = findListView(latestDialog().window!!.decorView)!!
        val i = (0 until list.adapter.count).first {
            list.adapter.getView(it, null, list).text(R.id.monthly_item_name) == name
        }
        list.performItemClick(list, i, i.toLong())
        idleMain()
    }

    private fun assertBookedOnceAsSavings() {
        latestDialog().press(DialogInterface.BUTTON_POSITIVE)
        drainUntil { fake.requested("POST", "api/entries/latest.json_array") }
        drainUntil { LocalReviewQueue.count(app) == 0 }
        assertEquals("one entry for the two legs", 1, fake.count("POST", "api/entries/latest.json_array"))
        val body = postedEntryBody()
        assertTrue(body, body.contains("\"item\":\"적금\""))
        assertTrue(body, body.contains("\"l_account_id\":\"x356\""))
        assertTrue(body, body.contains("\"r_account_id\":\"x4\""))
        assertTrue(body, body.contains("\"money\":10000"))
        assertNull("neither notification says 적금", MerchantMappingDBHandler(app).find("적금", "transfer"))
    }

    @Test
    fun mergingATransfer_offersTheMonthlyItemItLooksLike() {
        val activity = transferWithMonthlyItems(savingsDue = "20261225")
        activity.row(1).tap(R.id.btn_merge_transfer)
        val suggested = latestDialog().findViewById<TextView>(R.id.btn_merge_monthly_suggested)!!
        assertEquals(View.VISIBLE, suggested.visibility)
        assertTrue(suggested.text.toString(), suggested.text.contains("적금"))
        // They were once drawn white on the white dialog.
        for (button in listOf(suggested, latestDialog().findViewById<TextView>(R.id.btn_merge_monthly_pick)!!)) {
            val contrast = androidx.core.graphics.ColorUtils.calculateContrast(
                androidx.core.graphics.ColorUtils.compositeColors(button.currentTextColor, android.graphics.Color.WHITE),
                android.graphics.Color.WHITE)
            assertTrue("readable on the dialog: $contrast", contrast > 4.5)
        }
        suggested.performClick()
        idleMain()
        assertBookedOnceAsSavings()
    }

    @Test
    fun mergingATransfer_canBeBookedAsAnyMonthlyItem() {
        val activity = transferWithMonthlyItems(savingsDue = "20261205")
        activity.row(0).tap(R.id.btn_merge_transfer)
        val merge = latestDialog()
        assertEquals("not near its due day", View.GONE,
            merge.findViewById<View>(R.id.btn_merge_monthly_suggested)!!.visibility)
        merge.findViewById<View>(R.id.btn_merge_monthly_pick)!!.performClick()
        idleMain()
        assertFalse(merge.isShowing)
        pickMonthly("적금")
        assertBookedOnceAsSavings()
    }

    @Test
    fun monthlyLinkOnOneLeg_toATransferItem_booksBothLegsOnce() {
        val activity = transferWithMonthlyItems(savingsDue = "20261205")
        activity.row(1).tap(R.id.btn_monthly_link)
        pickMonthly("적금")
        assertBookedOnceAsSavings()
    }

    @Test
    fun monthlyLinkOnOneLeg_toAnExpense_canBeConfirmedOnItsOwn() {
        val activity = transferWithMonthlyItems(savingsDue = "20261205")
        activity.row(1).tap(R.id.btn_monthly_link)
        pickMonthly("월세")
        assertTrue(activity.row(1).visible(R.id.btn_confirm))
        assertFalse(activity.row(0).visible(R.id.btn_confirm))
        activity.row(1).tap(R.id.btn_confirm)
        drainUntil { LocalReviewQueue.count(app) == 1 }
        assertTrue(postedEntryBody().contains("\"item\":\"월세\""))
    }

    @Test
    fun leavingTheScreenMidBooking_stillFinishesTheBooking() {
        initSession()
        learned("편의점알파")
        val item = cardNoti("편의점알파", "3,500")
        val controller = Robolectric.buildActivity(BankNotificationReviewActivity::class.java).setup()
        val activity = controller.get()
        activity.waitClassified()

        fake.delayMs = 1500
        activity.row().tap(R.id.btn_confirm)
        assertTrue(ConfirmBookings.isInFlight(item.id))
        controller.pause().stop().destroy()
        assertTrue("the answer is still expected after the screen is gone", ConfirmBookings.isInFlight(item.id))

        drainUntil { LocalReviewQueue.count(app) == 0 && !ConfirmBookings.isInFlight(item.id) }
        assertEquals(3, MerchantMappingDBHandler(app).find("편의점알파", "expense")!!.hitCount)
    }
}
