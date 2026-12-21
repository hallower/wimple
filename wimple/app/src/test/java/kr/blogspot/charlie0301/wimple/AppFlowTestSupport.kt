package kr.blogspot.charlie0301.wimple

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.fail
import org.robolectric.Shadows.shadowOf
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stand-in for the Whooing server that answers every endpoint the launch flow calls, by
 * path rather than in order, so a screen may fire its requests in any order.
 */
class FakeWhooingServer : Closeable {

    val server = MockWebServer()

    /** Request paths in the order they arrived, query string included. */
    val paths = CopyOnWriteArrayList<String>()

    /** Request methods, parallel to [paths]. */
    val methods = CopyOnWriteArrayList<String>()

    /** Request bodies in the order they arrived. */
    val bodies = CopyOnWriteArrayList<String>()

    /** Path prefixes (without the leading slash) that answer a server error. */
    val failing = mutableSetOf<String>()

    /** Path prefix (without the leading slash) to the body answered for it, before the defaults. */
    val custom = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Milliseconds every response is held back, to observe a screen while a request is out. */
    @Volatile
    var delayMs = 0L

    /** Path prefix (without the leading slash) to the milliseconds its answers are held back. */
    val delays = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Path prefixes (without the leading slash) whose next request is read and then answered
     * by closing the connection: the server may have stored it, the app hears nothing.
     */
    val dropOnce: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Answers by method and path with query, for answers that depend on the request; null passes. */
    @Volatile
    var responder: ((method: String, pathWithQuery: String) -> String?)? = null

    var tempToken = """{"token":"tmp1"}"""
    var accessToken = """{"token":"newtok","token_secret":"newsec","user_id":"u9"}"""
    var user = """{"code":200,"rest_of_api":"199","results":
        {"user_id":"u1","username":"홍길동","created_timestamp":"1600000000","image_url":"","mileage":"0","level":"2"}}"""
    var sections = """{"code":200,"rest_of_api":"198","results":{
        "s1":{"section_id":"s1","title":"가계부","memo":"","currency":"KRW","total_assets":"0","total_liabilities":"0",
              "skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd","isolation":"n"}}}"""
    var defaultSection = """{"code":200,"rest_of_api":"197","results":
        {"section_id":"s7","title":"우리집","memo":"","currency":"KRW","total_assets":"0","total_liabilities":"0",
         "skin_id":"1","decimal_places":"0","date_format":"yyyyMMdd"}}"""
    var accounts = """{"code":200,"rest_of_api":"196","results":{
        "assets":[{"account_id":"x1","type":"account","title":"현금","memo":"","open_date":"20200101","close_date":"29991231","category":""}],
        "expenses":[{"account_id":"x41","type":"account","title":"식비","memo":"","open_date":"20200101","close_date":"29991231","category":""}]}}"""
    var notifications = """{"code":200,"rest_of_api":"195","results":{"notification":{"badgeCount":0}}}"""
    var entries = """{"code":200,"rest_of_api":"194","results":{"rows":[]}}"""
    var latestItems = """{"code":200,"rest_of_api":"193","results":[]}"""
    var monthlyItems = """{"code":200,"rest_of_api":"192","results":{"slot1":[]}}"""
    var postEntry = """{"code":200,"rest_of_api":"191","results":[{"entry_id":"e9","entry_date":"20261221"}]}"""
    var putEntry = """{"code":200,"rest_of_api":"190","results":{"entry_id":"e1","l_account":"expenses","l_account_id":"x41",
        "r_account":"assets","r_account_id":"x1","item":"점심","money":"10000","memo":"","app_id":"140","entry_date":"20261220"}}"""
    var deleteEntry = """{"code":200,"rest_of_api":"189","results":[]}"""

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val method = request.method ?: "GET"
                paths.add(path)
                methods.add(method)
                bodies.add(request.body.readUtf8())
                val p = path.substringBefore('?').removePrefix("/")
                val held = delays.entries.firstOrNull { p.startsWith(it.key) }?.value ?: delayMs
                dropOnce.firstOrNull { p.startsWith(it) }?.let {
                    dropOnce.remove(it)
                    return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
                if (failing.any { p.startsWith(it) }) return json("""{"code":500,"message":"server"}""", held)
                custom.entries.firstOrNull { p.startsWith(it.key) }?.let { return json(it.value, held) }
                responder?.invoke(method, path.removePrefix("/"))?.let { return json(it, held) }
                val body = when {
                    method == "POST" && p == "api/entries/latest.json_array" -> postEntry
                    method == "PUT" && p.startsWith("api/entries/") -> putEntry
                    method == "DELETE" && p.startsWith("api/entries/") -> deleteEntry
                    p == "api/entries.json_array" -> entries
                    p == "api/entries/latest_items.json_array" -> latestItems
                    p == "api/monthly_items.json_array" -> monthlyItems
                    p.startsWith("app_auth/request_token") -> tempToken
                    p.startsWith("app_auth/access_token") -> accessToken
                    p == "api/user.json" -> user
                    p == "api/sections.json" -> sections
                    p == "api/sections/default.json" -> defaultSection
                    p == "api/accounts.json_array" -> accounts
                    p == "api/notifications.json" -> notifications
                    else -> """{"code":200,"rest_of_api":"100","results":[]}"""
                }
                return json(body, held)
            }
        }
        server.start()
        WimpleImpl.setServiceHostForTest(server.url("/").toString())
    }

    fun requested(prefix: String) = paths.any { it.removePrefix("/").startsWith(prefix) }

    fun requested(method: String, prefix: String) =
        paths.indices.any { methods[it] == method && paths[it].removePrefix("/").startsWith(prefix) }

    fun count(method: String, prefix: String) =
        paths.indices.count { methods[it] == method && paths[it].removePrefix("/").startsWith(prefix) }

    /** The decoded body of the first request matching [method] and [prefix], or null. */
    fun body(method: String, prefix: String): String? =
        paths.indices.firstOrNull { methods[it] == method && paths[it].removePrefix("/").startsWith(prefix) }
            ?.let { java.net.URLDecoder.decode(bodies[it], "UTF-8") }

    override fun close() {
        server.shutdown()
        WimpleImpl.setServiceHostForTest("https://whooing.com/")
    }

    private fun json(body: String, heldMs: Long) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setHeadersDelay(heldMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        .setBody(body)
}

object AppFlowTestSupport {

    fun authPrefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(WimpleImpl.settingsKey, Context.MODE_PRIVATE)

    /** Starts every test from a blank install: no session, no preferences, no caches. */
    fun freshInstall(app: Application) {
        WimpleImpl.getInstance().resetForTest()
        // A new process: the app lock has not been passed yet.
        AppLock.resetForTest()
        authPrefs(app).edit().clear().apply()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().apply()
    }

    fun agreeTerms(app: Application) {
        authPrefs(app).edit().putBoolean("terms_agreed", true).apply()
    }

    /** A completed login on an earlier launch; [sectionId] null means no section chosen yet. */
    fun seedSession(app: Application, sectionId: String? = "s1", userId: String = "u1") {
        authPrefs(app).edit()
            .putString("token", "tok")
            .putString("token_secret", "sec")
            .putString("userid", userId)
            .putString("section_id", sectionId ?: "")
            .putString("section_name", if (sectionId == null) "" else "가계부")
            .apply()
    }

    /** Marks the launch dialogs (backup restore offer, automatic-entry pitch) as already handled. */
    fun skipLaunchPrompts(app: Application) {
        authPrefs(app).edit().putBoolean("backup_first_run_checked", true).apply()
        PreferenceManager.getDefaultSharedPreferences(app).edit()
            .putInt(LocalReviewSuggestion.KEY_LAST_VERSION, BuildConfig.VERSION_CODE)
            .putBoolean("local_review_suggestion_rule_pitched", true)
            .apply()
    }

    /** Runs the API response looper and the main looper until [until] holds. */
    fun drainUntil(timeoutMs: Long = 5000, until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(WimpleImpl.getInstance().dispatchLooperForTest()).idle()
            shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(20)
        }
        fail("timed out waiting for the screen")
    }

    fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs both loopers for [ms], for work that has no single observable end. */
    fun settle(ms: Long = 300) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            shadowOf(WimpleImpl.getInstance().dispatchLooperForTest()).idle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }
}
