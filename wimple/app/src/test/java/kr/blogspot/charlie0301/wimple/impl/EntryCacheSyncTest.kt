package kr.blogspot.charlie0301.wimple.impl

import android.app.Application
import android.content.Context
import android.content.Intent
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.agreeTerms
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.drainUntil
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.freshInstall
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.idleMain
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.seedSession
import kr.blogspot.charlie0301.wimple.AppFlowTestSupport.skipLaunchPrompts
import kr.blogspot.charlie0301.wimple.FakeWhooingServer
import kr.blogspot.charlie0301.wimple.R
import kr.blogspot.charlie0301.wimple.WimpleActivity
import kr.blogspot.charlie0301.wimple.model.Entry
import org.json.JSONObject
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
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * The background fill of the entry cache with the last three months (the pool the
 * notification classifier matches against), and what is kept of items and entries when
 * the server's list changes or the ledger is switched.
 */
@RunWith(RobolectricTestRunner::class)
class EntryCacheSyncTest {

    private lateinit var fake: FakeWhooingServer
    private lateinit var app: Application
    private val wimple = WimpleImpl.getInstance()
    private val entries = "api/entries.json_array"
    private val latestItems = "api/entries/latest_items.json_array"
    private val day = DateTimeFormatter.BASIC_ISO_DATE
    // Fixed when the test starts: a run that crosses midnight must not move it halfway.
    private val today: LocalDate = LocalDate.now()

    @Before
    fun setUp() {
        fake = FakeWhooingServer()
        app = RuntimeEnvironment.getApplication()
        freshInstall(app)
        agreeTerms(app)
        skipLaunchPrompts(app)
        seedSession(app)
        coldStart()
        val warm = Robolectric.buildActivity(
            WimpleActivity::class.java,
            Intent(app, WimpleActivity::class.java).putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_transaction_insert)
        ).setup()
        drainUntil { wimple.isInitializedFinished }
        warm.pause().stop().destroy()
        idleMain()
        wimple.clearAllDBRecords()
    }

    @After
    fun tearDown() {
        fake.close()
        wimple.resetForTest()
    }

    private fun prefs() = app.getSharedPreferences("wimple.entrycache", Context.MODE_PRIVATE)

    private fun syncedAt() = prefs().getLong(EntryManager.KEY_SYNC_AT, 0L)

    /** A new process: what the app only remembered in memory is forgotten. */
    private fun coldStart() {
        try {
            EntryManager::class.java.getDeclaredField("lastAttemptAt").apply { isAccessible = true }.setLong(null, 0L)
        } catch (_: NoSuchFieldException) {
            // Nothing about the sync is kept in memory only.
        }
    }

    private fun row(id: Long, date: LocalDate) = """{"entry_id":"$id","l_account":"expenses","l_account_id":"x41",
        "r_account":"assets","r_account_id":"x1","item":"점심","money":"10000","memo":"","app_id":"140",
        "entry_date":"${date.format(day)}.0001","total":"0"}""".trimIndent()

    private fun answer(rows: List<String>) =
        """{"code":200,"rest_of_api":"194","results":{"rows":[${rows.joinToString(",")}]}}"""

    private fun endDateOf(path: String) =
        LocalDate.parse(Regex("end_date=(\\d{8})").find(path)!!.groupValues[1], day)

    private fun idOf(date: LocalDate, n: Int) = date.format(day).toLong() * 100 + n

    /** Thirty entries a day: a page of forty moves the fetch back by one day only. */
    private fun busyLedger() {
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) {
                val end = endDateOf(path)
                answer((1..30).map { row(idOf(end, it), end) } + (1..10).map { row(idOf(end.minusDays(1), it), end.minusDays(1)) })
            } else null
        }
    }

    private fun entryRequests() = fake.paths.filter { it.removePrefix("/").startsWith(entries) }

    private fun cached(id: Long): Entry? = wimple.getEntry(id.toString())

    /**
     * A ledger too big for one run never counted as fetched, so the whole run of fifteen
     * requests was repeated on every launch of the app, out of the daily request quota.
     */
    @Test
    fun aBusyLedger_isFetchedInInstalments_notFromTheStartOnEveryLaunch() {
        busyLedger()

        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { entryRequests().size == 15 }
        AppFlowTestSupport.settle(500)
        assertEquals(15, entryRequests().size)

        coldStart()
        assertFalse("not again right after a restart", wimple.syncEntryCacheIfNeeded())
        AppFlowTestSupport.settle(500)
        assertEquals(15, entryRequests().size)

        // Hours later the fetch goes on from where it stopped.
        prefs().edit().remove("pref_entryCacheSyncAttemptAt").apply()
        coldStart()
        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { entryRequests().size == 30 }

        assertEquals(today.minusDays(15), endDateOf(entryRequests()[15]))
        assertNotNull("the first instalment is kept", cached(idOf(today, 1)))
    }

    @Test
    fun aLedgerThatFitsInOneRun_isMarkedFetched_andRowsDeletedElsewhereGo() {
        val old = today.minusDays(10)
        wimple.entryDBHandler.insert(listOf(Entry(JSONObject(row(777, old)))))
        assertNotNull(cached(777))
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) answer((1..3).map { row(it.toLong(), today.minusDays(5)) }) else null
        }

        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { syncedAt() > 0 }

        assertEquals(1, entryRequests().size)
        assertNotNull(cached(1))
        assertNull("deleted on another device: gone from the cache", cached(777))
        assertFalse("done for this week", wimple.syncEntryCacheIfNeeded())
    }

    /**
     * A day with more entries than a page holds: its rest is asked for by the day's own
     * row numbers. The rows beyond the first page used to be skipped.
     */
    @Test
    fun aDayWithMoreEntriesThanAPage_isFetchedToItsEnd() {
        val busyDay = today.minusDays(3)
        wimple.entryDBHandler.insert(listOf(Entry(JSONObject(row(777, today.minusDays(10))))))
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) busyDayAnswer(path, busyDay, 150) else null
        }

        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { syncedAt() > 0 }

        for (n in 1..150) assertNotNull("row $n", cached(idOf(busyDay, 0) * 10 + n))
        assertNotNull(cached(1))
        assertNull("everything was seen, so this one is gone", cached(777))
    }

    /** The list screen moves back by days: what it was not given of a day never came. */
    @Test
    fun theList_isGivenADayWithMoreEntriesThanAPage_toItsEnd() {
        val busyDay = today.minusDays(3)
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) busyDayAnswer(path, busyDay, 46) else null
        }

        assertTrue(wimple.getAllEntries(busyDay.format(day), today.minusDays(30).format(day), 0))
        drainUntil { cached(idOf(busyDay, 0) * 10 + 1) != null }

        assertEquals(2, entryRequests().size)
        for (n in 1..46) assertNotNull("row $n", cached(idOf(busyDay, 0) * 10 + n))
    }

    @Test
    fun theList_asksOnlyOnce_whenAFullPageReachesAnEarlierDay() {
        busyLedger()

        assertTrue(wimple.getAllEntries(today.format(day), today.minusDays(30).format(day), 0))
        drainUntil { cached(idOf(today, 1)) != null }
        AppFlowTestSupport.settle(300)

        assertEquals(1, entryRequests().size)
    }

    /** [count] entries on [busyDay] and one older one, paged as the server does it. */
    private fun busyDayAnswer(path: String, busyDay: LocalDate, count: Int): String {
        fun numbered(n: Int) = row(idOf(busyDay, 0) * 10 + n, busyDay).replace(".0001", ".%04d".format(n))
        val limit = Regex("limit=(\\d+)").find(path)!!.groupValues[1].toInt()
        val max = Regex("max=([0-9.]+)").find(path)?.groupValues?.get(1)
        val start = Regex("start_date=(\\d{8})").find(path)!!.groupValues[1]
        val older = today.minusDays(20)
        val all = (count downTo 1).map { busyDay.format(day) + ".%04d".format(it) to numbered(it) } +
            (older.format(day) + ".0001" to row(1, older))
        return answer(all.filter { (d, _) ->
            d.take(8) <= endDateOf(path).format(day) && d.take(8) >= start && (max == null || d < max)
        }.take(limit).map { it.second })
    }

    /**
     * Such a day whose rest cannot be fetched must not keep the sync from ever counting
     * as done while the day is within the three months.
     */
    @Test
    fun aDayWhoseRestCannotBeFetched_doesNotKeepTheSyncFromFinishing() {
        val busyDay = today.minusDays(3)
        wimple.entryDBHandler.insert(listOf(Entry(JSONObject(row(777, today.minusDays(10))))))
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) {
                when (endDateOf(path)) {
                    today -> answer((1..20).map { row(idOf(today.minusDays(1), it), today.minusDays(1)) } +
                        (1..20).map { row(idOf(busyDay, it), busyDay) })
                    busyDay -> answer((1..40).map { row(idOf(busyDay, it), busyDay) })
                    else -> answer((1..5).map { row(idOf(today.minusDays(20), it), today.minusDays(20)) })
                }
            } else null
        }

        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { syncedAt() > 0 }

        assertNotNull(cached(idOf(today.minusDays(20), 5)))
        assertNotNull("rows may have been skipped, so nothing is taken for deleted", cached(777))
    }

    /**
     * Switching the ledger empties the caches. A fetch of the old ledger that was still
     * out used to write its rows into the new ledger's cache and mark it as fetched.
     */
    @Test
    fun aFetchStillOutWhenTheLedgerIsSwitched_writesNothingIntoTheNewCache() {
        fake.delays[entries] = 600
        fake.responder = { method, path ->
            if (method == "GET" && path.startsWith(entries)) answer((1..3).map { row(it.toLong(), today.minusDays(5)) }) else null
        }

        assertTrue(wimple.syncEntryCacheIfNeeded())
        drainUntil { entryRequests().isNotEmpty() }
        wimple.clearAllDBRecords()
        AppFlowTestSupport.settle(1500)

        assertTrue("no row of the old ledger", wimple.entryDBHandler.allEntrys.isEmpty())
        assertEquals("not marked as fetched", 0L, syncedAt())
    }

    /** Item names the server no longer lists used to stay in the suggestions for good. */
    @Test
    fun latestItems_theServerNoLongerLists_leaveTheCache() {
        fun item(id: String, name: String) =
            """{"item_id":"$id","l_account":"expenses","l_account_id":"x41","r_account":"assets","r_account_id":"x1","item":"$name","money":"10000"}"""
        fake.latestItems = """{"code":200,"rest_of_api":"193","results":[${item("i1", "점심")},${item("i2", "커피")}]}"""
        assertTrue(wimple.getLatestItems(true))
        drainUntil { wimple.latestItemDBHandler.allItems.size == 2 }

        fake.latestItems = """{"code":200,"rest_of_api":"193","results":[${item("i1", "점심")}]}"""
        val before = fake.count("GET", latestItems)
        assertTrue(wimple.getLatestItems(true))
        drainUntil { fake.count("GET", latestItems) > before }
        AppFlowTestSupport.settle(500)

        assertEquals(listOf("점심"), wimple.latestItemDBHandler.allItems.map { it.item })
    }
}
