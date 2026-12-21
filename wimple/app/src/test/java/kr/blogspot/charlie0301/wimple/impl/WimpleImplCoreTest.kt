package kr.blogspot.charlie0301.wimple.impl

import android.app.Application
import android.content.Context
import kr.blogspot.charlie0301.wimple.SplashScreenActivity
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.AccountState
import kr.blogspot.charlie0301.wimple.model.Budget
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.model.Section
import kr.blogspot.charlie0301.wimple.model.UserInfo
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/**
 * Regression tests for the session/API core: [WimpleImpl] against a local server, with the
 * responses observed through the listeners the screens use. They fix the current behaviour
 * so the core can be changed without breaking login, loading and booking.
 */
@RunWith(RobolectricTestRunner::class)
class WimpleImplCoreTest {

    private lateinit var server: MockWebServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val responses = RecordingResponseListener()
    private val statuses = RecordingStatusListener()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        WimpleImpl.setServiceHostForTest(server.url("/").toString())
        app = RuntimeEnvironment.getApplication()
        wimple.resetForTest()
        // A stored session, as after a completed login on an earlier launch.
        app.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE).edit()
            .clear()
            .putString("token", "tok")
            .putString("token_secret", "sec")
            .putString("userid", "u1")
            .apply()
        wimple.setApplicationContext(app)
        wimple.setResponseListener(responses)
        wimple.setStatusListener(statuses)
        wimple.clearAllDBRecords()
    }

    @After
    fun tearDown() {
        server.shutdown()
        wimple.resetForTest()
        WimpleImpl.setServiceHostForTest("https://whooing.com/")
    }

    // -------------------- helpers --------------------

    private fun json(body: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setBody(body)

    private fun section(id: String, title: String, isolation: String = "n") = """
        "$id":{"section_id":"$id","title":"$title","memo":"","currency":"KRW","total_assets":"0",
        "total_liabilities":"0","skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd","isolation":"$isolation"}
    """.trimIndent()

    private fun account(id: String, title: String, open: String = "20200101", close: String = "29991231") =
        """{"account_id":"$id","type":"account","title":"$title","memo":"","open_date":"$open","close_date":"$close","category":""}"""

    private fun entry(id: String, date: String, item: String = "점심", money: String = "10000") =
        """{"entry_id":"$id","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1",
        "item":"$item","money":"$money","memo":"","app_id":"140","entry_date":"$date"}""".trimIndent()

    /** Drains the response looper until [until] holds (the API threads post to it). */
    private fun drain(timeoutMs: Long = 5000, until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(wimple.dispatchLooperForTest()).idle()
            if (until()) return
            Thread.sleep(20)
        }
        fail("timed out waiting for the response")
    }

    /** Loads the section list, which is what marks the session as initialised. */
    private fun initialise() {
        server.enqueue(json("""{"code":200,"results":{${section("s1", "가계부")}}}"""))
        assertTrue(wimple.getAllSections(true))
        drain { responses.sections != null }
        server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue(wimple.isInitializedFinished())
        wimple.setDefaultSectionID("s1")
        responses.sections = null
    }

    /** Requests made after [initialise]. */
    private fun requestsAfterInitialise() = server.requestCount - 1

    // -------------------- session --------------------

    @Test
    fun storedSession_isRestored_andLogoutClearsIt() {
        assertTrue(wimple.isAuthed())
        assertEquals("tok", wimple.token)
        assertEquals("u1", wimple.userID)
        assertFalse(wimple.isInitializedFinished())

        wimple.cleanAuth()

        assertFalse(wimple.isAuthed())
        assertEquals("", wimple.token)
        assertEquals("", wimple.userID)
        val prefs = app.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
        assertEquals("", prefs.getString("token", null))
    }

    @Test
    fun accessToken_isStored_andAnnounced() {
        server.enqueue(json("""{"token":"newtok","token_secret":"newsec","user_id":"u9"}"""))

        assertTrue(wimple.getAccessToken("temp", "1234"))
        drain { responses.accessToken != null }

        assertEquals(true, responses.accessTokenStatus)
        assertEquals("newtok", wimple.token)
        assertEquals("u9", wimple.userID)
        assertTrue(wimple.isAuthed())
        val prefs = app.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
        assertEquals("newtok", prefs.getString("token", null))
        assertEquals("u9", prefs.getString("userid", null))
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/app_auth/access_token", request.path)
        assertTrue(request.body.readUtf8().contains("pin=1234"))
    }

    @Test
    fun requests_carryTheSignedApiKeyHeader() {
        server.enqueue(json("""{"code":200,"results":{${section("s1", "가계부")}}}"""))
        wimple.getAllSections(true)
        drain { responses.sections != null }

        val key = server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-API-KEY")!!
        assertTrue(key.contains("app_id=140"))
        assertTrue(key.contains("token=tok"))
        assertTrue(key.contains("nounce="))
        assertTrue(key.contains("signiture="))
    }

    // -------------------- sections --------------------

    @Test
    fun allSections_skipsIsolatedSections_andMarksInitialised() {
        server.enqueue(json("""{"code":200,"results":{${section("s1", "가계부")},${section("s2", "격리", "y")}}}"""))

        assertTrue(wimple.getAllSections(true))
        drain { responses.sections != null }

        assertEquals(true, responses.sectionsStatus)
        assertEquals(listOf("s1"), responses.sections!!.map { it.id })
        assertEquals(true, statuses.loggedIn)
        assertTrue(wimple.isInitializedFinished())
    }

    @Test
    fun allSections_serverError_reportsFailureWithEmptyList() {
        server.enqueue(json("""{"code":500,"message":"server"}"""))

        wimple.getAllSections(true)
        drain { responses.sections != null }

        assertEquals(false, responses.sectionsStatus)
        assertTrue(responses.sections!!.isEmpty())
        assertEquals(false, statuses.loggedIn)
    }

    @Test
    fun allSections_refusedWhenNotAuthed() {
        wimple.cleanAuth()
        assertFalse(wimple.getAllSections(true))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun defaultSection_isCached_andRememberedInTheAuthStore() {
        server.enqueue(json("""{"code":200,"rest_of_api":"150","results":
            {"section_id":"s7","title":"우리집","memo":"","currency":"KRW","total_assets":"0","total_liabilities":"0",
             "skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd"}}""".trimIndent()))

        assertTrue(wimple.getDefaultSections(true))
        drain { responses.sections != null }

        assertEquals("s7", wimple.defaultSectionID)
        val prefs = app.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)
        assertEquals("s7", prefs.getString("section_id", null))
        assertEquals("우리집", prefs.getString("section_name", null))
        assertEquals(150, wimple.remainedAPICall)

        // Second call without force: served from the cache, no request.
        responses.sections = null
        assertTrue(wimple.getDefaultSections(false))
        drain { responses.sections != null }
        assertEquals("s7", responses.sections!!.first().id)
        assertEquals(1, server.requestCount)
    }

    // -------------------- temp token --------------------

    @Test
    fun tempTokenFailure_isReported_andTheDispatcherKeepsWorking() {
        wimple.cleanAuth()
        server.enqueue(json("""{"code":500,"message":"server"}"""))

        assertTrue(wimple.getTempToken())
        drain { responses.tempTokenStatus != null }

        assertEquals(false, responses.tempTokenStatus)
        assertNull(responses.tempToken)
        assertTrue(wimple.dispatchLooperForTest().thread.isAlive)

        // The next response still gets through.
        server.enqueue(json("""{"token":"tmp2"}"""))
        responses.tempTokenStatus = null
        wimple.getTempToken()
        drain { responses.tempTokenStatus != null }
        assertEquals("tmp2", responses.tempToken)
    }

    // -------------------- user info --------------------

    @Test
    fun userInfo_setsTheQuotaLevel_andIsCached() {
        server.enqueue(json("""{"code":200,"rest_of_api":"199","results":
            {"user_id":"u1","username":"홍길동","created_timestamp":"1600000000","image_url":"","mileage":"0","level":"2"}}""".trimIndent()))

        assertTrue(wimple.getUserInfo(true))
        drain { responses.userInfo != null }

        assertEquals("홍길동", responses.userInfo!!.name)
        assertEquals(199, wimple.remainedAPICall)

        responses.userInfo = null
        wimple.getUserInfo(false)
        drain { responses.userInfo != null }
        assertEquals("홍길동", responses.userInfo!!.name)
        assertEquals(1, server.requestCount)
    }

    // -------------------- accounts --------------------

    @Test
    fun accounts_areFilteredByDate_andCachedUntilForced() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"140","results":{
            "assets":[${account("x1", "현금")},${account("x2", "옛통장", "20100101", "20151231")}],
            "expenses":[${account("x41", "식비")}]}}""".trimIndent()))

        assertTrue(wimple.getAllAccounts("20261221", true))
        drain { responses.accounts != null }

        assertEquals(true, responses.accountsStatus)
        assertEquals(listOf("x1", "x41"), responses.accounts!!.map { it.id })
        // The cache keeps every account; the filter is applied per request date.
        assertEquals(3, wimple.cachedAccounts.size)

        // A date before the two current accounts were opened: only the old one is shown.
        responses.accounts = null
        wimple.getAllAccounts("20120101", false)
        drain { responses.accounts != null }
        assertEquals(listOf("x2"), responses.accounts!!.map { it.id })
        assertEquals(1, requestsAfterInitialise())
    }

    /** An account closed for another, the count unchanged: the cache holds the new one only. */
    @Test
    fun accounts_aReplacedAccount_leavesTheCache() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"140","results":{
            "assets":[${account("x1", "현금")},${account("x2", "옛통장")}]}}""".trimIndent()))
        wimple.getAllAccounts("20261221", true)
        drain { responses.accounts != null }

        responses.accounts = null
        server.enqueue(json("""{"code":200,"rest_of_api":"139","results":{
            "assets":[${account("x1", "현금")},${account("x3", "새통장")}]}}""".trimIndent()))
        wimple.getAllAccounts("20261221", true)
        drain { responses.accounts != null }

        assertEquals(setOf("x1", "x3"), wimple.cachedAccounts.map { it.id }.toSet())
    }

    /** Signed out while the accounts were on their way: they were stored for the next user. */
    @Test
    fun accounts_anAnswerAfterTheCachesWereEmptied_isNotStored() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"140","results":{
            "assets":[${account("x1", "현금")}]}}""".trimIndent()).setHeadersDelay(400, java.util.concurrent.TimeUnit.MILLISECONDS))
        wimple.getAllAccounts("20261221", true)
        Thread.sleep(100)

        wimple.clearAllDBRecords()
        drain { responses.accounts != null }

        assertTrue(wimple.cachedAccounts.isEmpty())
    }

    @Test
    fun accounts_forcedRefreshIsRefusedBeforeInitialisation() {
        assertFalse(wimple.getAllAccounts("20261221", true))
        assertEquals(0, server.requestCount)
    }

    // -------------------- entries --------------------

    /** The row count a caller asks for is what the server is asked for; none means the default page. */
    @Test
    fun entries_askForTheRequestedNumberOfRows() {
        initialise()

        server.enqueue(json("""{"code":200,"results":{"rows":[]}}"""))
        assertTrue(wimple.getAllEntries("20261221", "20261121", 10))
        val sized = server.takeRequest(5, TimeUnit.SECONDS)!!.path!!
        drain { wimple.getApiAvailableSemaphore("getAllEntries").availablePermits() == 1 }

        server.enqueue(json("""{"code":200,"results":{"rows":[]}}"""))
        assertTrue(wimple.getAllEntries("20261221", "20261121", 0))
        val defaulted = server.takeRequest(5, TimeUnit.SECONDS)!!.path!!
        drain { wimple.getApiAvailableSemaphore("getAllEntries").availablePermits() == 1 }

        assertTrue(sized, sized.contains("limit=10"))
        assertTrue(defaulted, defaulted.contains("limit=40"))
    }

    @Test
    fun latestEntries_askForTheRequestedNumberOfRows() {
        initialise()

        server.enqueue(json("""{"code":200,"results":[]}"""))
        assertTrue(wimple.getLatestEntries(5, false))
        val sized = server.takeRequest(5, TimeUnit.SECONDS)!!.path!!
        server.enqueue(json("""{"code":200,"results":[]}"""))
        assertTrue(wimple.getLatestEntries(0, false))
        val unsized = server.takeRequest(5, TimeUnit.SECONDS)!!.path!!

        assertTrue(sized, sized.contains("limit=5"))
        assertFalse(unsized, unsized.contains("limit"))
    }

    @Test
    fun makeEntry_postsTheEntry_andAnswersTheCallback() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"139","results":[{"entry_id":"e1","entry_date":"20261220"}]}"""))
        val left = Account("expenses", "x41", "account", "식비", "", "", "", "")
        val right = Account("assets", "x1", "account", "현금", "", "", "", "")
        var answered: Pair<Boolean, String>? = null

        assertTrue(wimple.makeEntry(1_797_814_800_000L, left, right, "점심", 10000.0, "") { ok, date ->
            answered = ok to date
        })
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        drain { answered != null }

        assertEquals(true to "20261220", answered)
        assertEquals("POST", request.method)
        assertEquals("/api/entries/latest.json_array", request.path)
        val body = java.net.URLDecoder.decode(request.body.readUtf8(), "UTF-8")
        assertTrue(body.contains("section_id=s1"))
        assertTrue(body.contains(""""l_account_id":"x41""""))
        assertTrue(body.contains(""""item":"점심""""))
        // The listener path is not used when a callback is given.
        assertNull(responses.madeEntryDate)
    }

    @Test
    fun makeEntry_withoutCallback_goesToTheListener_andFailureIsReported() {
        initialise()
        server.enqueue(json("""{"code":400,"message":"bad"}"""))
        val left = Account("expenses", "x41", "account", "식비", "", "", "", "")
        val right = Account("assets", "x1", "account", "현금", "", "", "", "")

        wimple.makeEntry(1_797_814_800_000L, left, right, "점심", 10000.0, "")
        drain { responses.madeEntryDate != null }

        assertEquals(false, responses.madeEntryStatus)
        assertEquals("", responses.madeEntryDate)
    }

    @Test
    fun makeEntry_refusedBeforeInitialisation() {
        val left = Account("expenses", "x41", "account", "식비", "", "", "", "")
        val right = Account("assets", "x1", "account", "현금", "", "", "", "")
        assertFalse(wimple.makeEntry(0L, left, right, "점심", 10000.0, ""))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun allEntries_areParsed_cached_andDeliveredNewestWindow() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"138","results":{"rows":[
            ${entry("e1", "20261220")},${entry("e2", "20261219", "Adjusted to close", "5")},
            {"entry_id":"e3","l_account":"assets","l_account_id":"x0","r_account":"assets","r_account_id":"x1",
             "item":"삭제됨","money":"1","memo":"","app_id":"140","entry_date":"20261218"}]}}""".trimIndent()))

        assertTrue(wimple.getAllEntries("20261221", "20261201"))
        drain { responses.entries != null }

        assertEquals(true, responses.entriesStatus)
        assertEquals(listOf("e1"), responses.entries!!.map { it.id })
        assertEquals(listOf("e1"), wimple.cachedEntries.map { it.id })
        assertEquals(138, wimple.remainedAPICall)
    }

    @Test
    fun allEntries_oneRequestAtATime_andTheGateReopensAfterwards() {
        initialise()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                json("""{"code":200,"rest_of_api":"1","results":{"rows":[${entry("e1", "20261220")}]}}""")
                    .setBodyDelay(300, TimeUnit.MILLISECONDS)
        }

        assertTrue(wimple.getAllEntries("20261221", "20261201"))
        // Refused while the first runs; the caller is told no response is coming.
        assertFalse(wimple.getAllEntries("20261221", "20261201"))
        drain { responses.entries != null }
        assertEquals(1, requestsAfterInitialise())

        responses.entries = null
        assertTrue(wimple.getAllEntries("20261221", "20261201"))
        drain { responses.entries != null }
        assertEquals(2, requestsAfterInitialise())
    }

    @Test
    fun invalidToken_onEntries_clearsTheSession_andRestartsAtTheSplash() {
        initialise()
        server.enqueue(json("""{"code":405,"message":"invalid token"}"""))

        wimple.getAllEntries("20261221", "20261201")
        // The failure is reported first; the session is cleared and the splash started
        // afterwards, on the request thread.
        drain { responses.entries != null && shadowOf(app).peekNextStartedActivity() != null }

        assertEquals(false, responses.entriesStatus)
        assertFalse(wimple.isAuthed())
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals(SplashScreenActivity::class.java.name, started!!.component!!.className)
        assertTrue(started.hasExtra("auth_again"))
    }

    @Test
    fun invalidToken_onAnyCall_reauthenticates_evenAsAnHttpStatus() {
        // Sections had no 405 handling of its own, and the code used to be lost when it came
        // as the HTTP status: both now go through the one central path.
        server.enqueue(MockResponse().setResponseCode(405)
            .setHeader("Content-Type", "application/json").setBody("""{"code":405,"message":"invalid token"}"""))

        wimple.getAllSections(true)
        drain { responses.sections != null && shadowOf(app).peekNextStartedActivity() != null }

        assertEquals(false, responses.sectionsStatus)
        assertFalse(wimple.isAuthed())
        assertEquals(SplashScreenActivity::class.java.name,
            shadowOf(app).nextStartedActivity!!.component!!.className)
    }

    @Test
    fun invalidToken_restartsOnlyOnce() {
        initialise()
        // Entries handles 405 itself as well as centrally: still one restart.
        server.enqueue(json("""{"code":405,"message":"invalid token"}"""))

        wimple.getAllEntries("20261221", "20261201")
        drain { responses.entries != null && shadowOf(app).peekNextStartedActivity() != null }
        Thread.sleep(100)

        assertNotNull(shadowOf(app).nextStartedActivity)
        assertNull(shadowOf(app).peekNextStartedActivity())
    }

    @Test
    fun invalidToken_reportedByManyRequestsAtOnce_restartsOnlyOnce() {
        // At start several requests are out together; a revoked token fails them all at the
        // same moment, each on its own thread.
        repeat(20) { round ->
            app.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE).edit()
                .putString("token", "tok").putString("token_secret", "sec").putString("userid", "u1").apply()
            wimple.resetForTest()
            wimple.setApplicationContext(app)
            assertTrue(wimple.isAuthed())
            val threads = 8
            val barrier = java.util.concurrent.CyclicBarrier(threads)
            val workers = (1..threads).map {
                Thread {
                    barrier.await()
                    wimple.handleRESTErrorResponse(405)
                }.apply { start() }
            }
            workers.forEach { it.join(5000) }

            var restarts = 0
            while (shadowOf(app).nextStartedActivity != null) restarts++
            assertEquals("round $round", 1, restarts)
            assertFalse(wimple.isAuthed())
        }
    }

    @Test
    fun failedTokenExchange_keepsTheExistingSession() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"code":400}"""))

        wimple.getAccessToken("temp", "0000")
        drain { responses.accessTokenStatus != null }

        assertEquals(false, responses.accessTokenStatus)
        assertEquals("tok", wimple.token)
        assertEquals("u1", wimple.userID)
        assertTrue(wimple.isAuthed())
    }

    @Test
    fun nonce_isUniqueAcrossThreads() {
        val seen = java.util.Collections.synchronizedSet(HashSet<Int>())
        val threads = (1..8).map {
            Thread { repeat(500) { seen.add(wimple.sequence) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(4000, seen.size)
    }

    @Test
    fun defaultSectionName_doesNotNeedAContext() {
        wimple.resetForTest()
        wimple.setDefaultSectionName("가계부")
        assertEquals("가계부", wimple.defaultSectionName)
        wimple.clearAllDBRecords()
    }

    // -------------------- items --------------------

    @Test
    fun monthlyItems_areReadFromSlots_andCached() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"120","results":{
            "slot1":[{"item_id":"m1","item":"관리비","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","money":"150000","due_date":"25"}],
            "other":[{"item_id":"m2","item":"무시","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","money":"1","due_date":"1"}]}}""".trimIndent()))

        assertTrue(wimple.getMonthlyItems(true))
        drain { responses.monthlyItems != null }

        assertEquals(listOf("관리비"), responses.monthlyItems!!.map { it.item })
        assertEquals("관리비", wimple.getMonthlyItem("m1").item)

        responses.monthlyItems = null
        wimple.getMonthlyItems(false)
        drain { responses.monthlyItems != null }
        assertEquals(listOf("관리비"), responses.monthlyItems!!.map { it.item })
        assertEquals(1, requestsAfterInitialise())
    }

    @Test
    fun aMonthlyItemOfTheSecondSlot_isDeletedFromThatSlot() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"120","results":{
            "slot1":[{"item_id":"m1","item":"관리비","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","money":"150000","due_date":"25"}],
            "slot2":[{"item_id":"m2","item":"보험","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","money":"30000","due_date":"5"}]}}""".trimIndent()))
        assertTrue(wimple.getMonthlyItems(true))
        drain { responses.monthlyItems != null }
        server.takeRequest(5, TimeUnit.SECONDS)

        server.enqueue(json("""{"code":200,"rest_of_api":"119","results":[]}"""))
        assertTrue(wimple.removeMonthlyItem("m2"))
        val deleted = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", deleted.method)
        // It used to go to slot1, where m2 is not: the item stayed on Whooing.
        assertEquals("/api/monthly_items/slot2/m2/s1.json_array", deleted.path)

        server.enqueue(json("""{"code":200,"rest_of_api":"118","results":[]}"""))
        assertTrue(wimple.removeMonthlyItem("m1"))
        assertEquals("/api/monthly_items/slot1/m1/s1.json_array", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    /** Listed from the phone's cache after a restart: the slot is looked up, not taken for slot1. */
    @Test
    fun aMonthlyItemWhoseSlotIsNotKnown_isLookedUpBeforeDeleting() {
        initialise()
        server.enqueue(json("""{"code":200,"rest_of_api":"120","results":{"slot1":[],"slot3":[{"item_id":"m3"}]}}"""))
        server.enqueue(json("""{"code":200,"rest_of_api":"119","results":[]}"""))
        assertTrue(wimple.removeMonthlyItem("m3"))

        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
        val deleted = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", deleted.method)
        assertEquals("/api/monthly_items/slot3/m3/s1.json_array", deleted.path)
    }

    /** An isolated ledger is hidden from the list but still exists. */
    @Test
    fun workingInAnIsolatedLedger_isNotMovedToAnother() {
        initialise()
        wimple.setDefaultSectionID("s2")
        server.enqueue(json("""{"code":200,"results":{${section("s1", "가계부")},${section("s2", "숨긴 가계부", "y")}}}"""))
        assertTrue(wimple.getAllSections(true))
        drain { responses.sections != null }

        assertEquals("s2", wimple.defaultSectionID)
    }

    /** The ledgers of a user who signed out meanwhile must not move the next user's. */
    @Test
    fun aSectionListAskedForByAnotherUser_isNotUsed() {
        initialise()
        server.enqueue(json("""{"code":200,"results":{${section("s1", "가계부")}}}""").setHeadersDelay(700, TimeUnit.MILLISECONDS))
        assertTrue(wimple.getAllSections(true))
        server.takeRequest(5, TimeUnit.SECONDS)
        wimple.cleanAuth()
        wimple.setDefaultSectionID("s9")
        drain { responses.sections != null }

        assertEquals("s9", wimple.defaultSectionID)
    }

    /** A failed request for the user's details does not count as an answer for six hours. */
    @Test
    fun userInfo_isAskedAgain_afterAFailedRequest() {
        initialise()
        // Details from an earlier launch are in the cache; the app has started anew since.
        server.enqueue(json("""{"code":200,"rest_of_api":"199","results":{"user_id":"u1","username":"홍길동",
            "created_timestamp":"1600000000","image_url":"","mileage":"0","level":"2"}}"""))
        assertTrue(wimple.getUserInfo(true))
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        WimpleImpl::class.java.getDeclaredField("userInfoFetchedAt").apply { isAccessible = true }.setLong(wimple, 0L)

        server.enqueue(json("""{"code":500,"message":"server"}"""))
        assertTrue(wimple.refreshUserInfo())
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        Thread.sleep(300)

        server.enqueue(json("""{"code":500,"message":"server"}"""))
        assertTrue(wimple.refreshUserInfo())
        assertNotNull("asked again", server.takeRequest(2, TimeUnit.SECONDS))
    }

    // -------------------- recording listeners --------------------

    class RecordingResponseListener : IWimpleResponseListener {
        var accessToken: Map<String, String>? = null
        var accessTokenStatus: Boolean? = null
        var userInfo: UserInfo? = null
        var sections: Collection<Section>? = null
        var sectionsStatus: Boolean? = null
        var accounts: Collection<Account>? = null
        var accountsStatus: Boolean? = null
        var entries: Collection<Entry>? = null
        var entriesStatus: Boolean? = null
        var madeEntryDate: String? = null
        var madeEntryStatus: Boolean? = null
        var monthlyItems: ArrayList<Item>? = null

        var tempTokenStatus: Boolean? = null
        var tempToken: String? = null
        override fun onGetAuthTempToken(status: Boolean, tempToken: String?) {
            tempTokenStatus = status; this.tempToken = tempToken
        }
        override fun onGetAuthAccessToken(status: Boolean, result: Map<String, String>?) {
            accessTokenStatus = status; accessToken = result
        }
        override fun onGetUserInfoResponseReceived(status: Boolean, info: UserInfo?) { userInfo = info }
        override fun onGetAllSectionResponseReceived(status: Boolean, list: Collection<Section>?) {
            sectionsStatus = status; sections = list
        }
        override fun onGetAllAccountResponseReceived(status: Boolean, list: Collection<Account>?) {
            accountsStatus = status; accounts = list
        }
        override fun onGetEntriesResponseReceived(status: Boolean, list: Collection<Entry>?) {
            entriesStatus = status; entries = list
        }
        override fun onGetLatestEntriesResponseReceived(status: Boolean, list: Collection<Entry>?) {}
        override fun onMakeEntryResponseReceived(status: Boolean, entryDate: String?) {
            madeEntryStatus = status; madeEntryDate = entryDate
        }
        override fun onModifyEntryResponseReceived(status: Boolean, entry: Entry?) {}
        override fun onRemoveEntryResponseReceived(status: Boolean, id: String?) {}
        override fun onPostPaymentsResponseReceived(status: Boolean) {}
        override fun onGetFrequentItemsResponseReceived(status: Boolean, list: Collection<Item>?) {}
        override fun onGetLatestItemsResponseReceived(status: Boolean, list: Collection<Item>?) {}
        override fun onGetMonthlyItemsResponseReceived(status: Boolean, list: ArrayList<Item>?) { monthlyItems = list }
        override fun onRemoveMonthlyItemResponseReceived(status: Boolean, id: String?) {}
        override fun onGetFinancialStateResponseReceived(status: Boolean, list: Collection<AccountState>?) {}
        override fun onGetIncomeAndExpenseResponseReceived(status: Boolean, list: Collection<AccountState>?) {}
        override fun onGetBudgetResponseReceived(status: Boolean, isIncome: Boolean, list: Map<String, Budget>?) {}
        override fun onPostNewsResponseReceived(status: Boolean, id: String?) {}
    }

    class RecordingStatusListener : IWimpleStatusListener {
        var loggedIn: Boolean? = null
        override fun onLoggedIn(status: Boolean) { loggedIn = status }
        override fun onLoggedOut() {}
        override fun onProfilePictureUpdated() {}
        override fun onNetworkConnectionEstablished() {}
        override fun onNetworkConnectionLost() {}
    }
}
