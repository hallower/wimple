package kr.blogspot.charlie0301.wimple.impl

import androidx.annotation.VisibleForTesting
import java.util.Locale
import android.content.SharedPreferences
import android.util.Log
import kr.blogspot.charlie0301.wimple.impl.RestAPIInvoker.HTTPMethod
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl.CommandID
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl.Path
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.math.BigDecimal
import java.net.URLEncoder
import java.util.*

internal class EntryManager(private val wimpl: IWimpleImpl) {

    fun getStoredEntries(): Boolean
    {
        if (null == wimpl.entryDBHandler) {
            return false
        }

        // The cache keeps CACHE_MONTHS of history so the bank-notification classifier has a
        // wider pool of past entries to match against, but the list screen keeps showing
        // only the last month (older rows are fetched by scrolling, as before).
        val cutoff = Calendar.getInstance().apply { add(Calendar.MONTH, -CACHE_MONTHS) }
        Log.d(LOG_TAG, "[StoredEntries] Flushing entries before " + cutoff.time.toString())
        wimpl.entryDBHandler.cleanOldEntries(cutoff.timeInMillis)

        val listFrom = Calendar.getInstance().apply { add(Calendar.MONTH, -1) }.timeInMillis
        val recent = wimpl.entryDBHandler.allEntrys.filter { (it.date ?: 0L) >= listFrom }
        Log.d(LOG_TAG, "[StoredEntries] Providing Stored Entries from Cache.")
        wimpl.sm(CommandID.CMD_GET_ENTRIES, 1, 0, ArrayList(recent))

        return true
    }

    /**
     * Fills the entry cache with the last [CACHE_MONTHS] months from the server, at most once
     * every [SYNC_INTERVAL_MS]. The list screen only fetches the latest 40 rows (plus what the
     * user scrolls to), so without this the classifier's candidate pool would be sparse.
     *
     * Pages backwards with limit=40 and stops after [SYNC_MAX_PAGES] calls so it never eats
     * a meaningful share of the daily API quota (level 2 = 200/day). A ledger too big for
     * one run is fetched in instalments: the next run, [RETRY_INTERVAL_MS] later at the
     * earliest, goes on from where this one stopped. The time of the last run is kept on
     * disk; kept in memory only, every launch of the app repeated the whole run.
     *
     * When one run fetched the whole window, cached rows in it that the server no longer
     * has (deleted on another device) are dropped.
     */
    fun syncEntryCacheIfNeeded(sectionID: String, prefs: SharedPreferences, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_SYNC_AT, 0L) < SYNC_INTERVAL_MS) return false
        // A failed or unfinished run is continued, but not on every screen resume or launch.
        if (!force && now - prefs.getLong(KEY_SYNC_ATTEMPT_AT, 0L) in 0 until RETRY_INTERVAL_MS) return false
        if (!syncRunning.compareAndSet(false, true)) return false
        prefs.edit().putLong(KEY_SYNC_ATTEMPT_AT, now).apply()
        // The caches may be emptied while this runs (logout, another ledger): from then on
        // nothing of this run may be written.
        val generation = wimpl.cacheGeneration

        object : Thread("EntryCacheSync") {
            override fun run() {
                try {
                    val outcome = syncEntryCache(sectionID, prefs.getString(KEY_SYNC_RESUME_END, null), generation)
                    if (wimpl.cacheGeneration != generation) return
                    when (outcome) {
                        is SyncOutcome.Done -> prefs.edit()
                            .putLong(KEY_SYNC_AT, System.currentTimeMillis())
                            .remove(KEY_SYNC_RESUME_END)
                            .apply()
                        is SyncOutcome.Unfinished -> prefs.edit()
                            .putString(KEY_SYNC_RESUME_END, outcome.resumeEnd)
                            .apply()
                        SyncOutcome.Nothing -> Unit
                    }
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "[EntryCacheSync] failed", e)
                } finally {
                    syncRunning.set(false)
                }
            }
        }.start()
        return true
    }

    private sealed class SyncOutcome {
        /** The window is fetched down to its start. */
        object Done : SyncOutcome()
        /** Stopped before the start of the window; the next run goes on at [resumeEnd]. */
        class Unfinished(val resumeEnd: String) : SyncOutcome()
        /** Nothing was fetched. */
        object Nothing : SyncOutcome()
    }

    private fun syncEntryCache(sectionID: String, resumeEnd: String?, generation: Int): SyncOutcome {
        val db = wimpl.entryDBHandler ?: return SyncOutcome.Nothing
        val windowStart = Calendar.getInstance().apply {
            add(Calendar.MONTH, -CACHE_MONTHS)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val todayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val startDate = DateFormatUtils.getServerDateString(windowStart.timeInMillis)
        val today = DateFormatUtils.getCurrentDateString()
        // An earlier run stopped at this day; go on from there while it is still in the window.
        val resumed = resumeEnd != null && resumeEnd.length == today.length && resumeEnd >= startDate && resumeEnd < today
        var endDate = if (resumed) resumeEnd!! else today

        val fetchedIds = HashSet<String>()
        var fetched = 0
        var complete = false
        var skippedRows = false
        for (page in 0 until SYNC_MAX_PAGES) {
            val path = "?section_id=$sectionID&start_date=$startDate&end_date=$endDate&limit=$PAGE_SIZE"
            val json = wimpl.invokeRESTAPI(HTTPMethod.GET, Path.ENTRIES_ALL + path, "") ?: break
            if (wimpl.cacheGeneration != generation) return SyncOutcome.Nothing
            if (!json.optString("code").startsWith("2")) {
                Log.e(LOG_TAG, "[EntryCacheSync] Error response - " + json.optString("message"))
                json.optString("code").toIntOrNull()?.let { wimpl.handleRESTErrorResponse(it) }
                break
            }
            wimpl.setRemainedAPICall(json.optString("rest_of_api"))
            val rows = json.optJSONObject("results")?.optJSONArray("rows") ?: JSONArray()

            val list = ArrayList<Entry>()
            parseRows(rows, list)
            for (i in 0 until rows.length()) {
                rows.optJSONObject(i)?.optString("entry_id")?.takeIf { it.isNotEmpty() }?.let { fetchedIds.add(it) }
            }
            db.insert(list)
            fetched += list.size

            if (rows.length() < PAGE_SIZE) { complete = true; break }

            // Rows come newest-first; continue from the oldest day on this page. Rows of
            // that day are fetched again (REPLACE makes it harmless). If the whole page is
            // one day, fetch the rest of it and step back a day. When the rest does not
            // come, nothing may be taken for deleted afterwards, but the run still finishes.
            val oldest = rows.optJSONObject(rows.length() - 1)?.optString("entry_date").orEmpty()
            val oldestDay = oldest.substringBefore(".")
            if (oldestDay.isEmpty() || oldestDay < startDate) { complete = true; break }
            endDate = if (oldestDay == endDate) {
                val restIsComplete = fetchRestOfDay(sectionID, oldest) { rest ->
                    val restList = ArrayList<Entry>()
                    parseRows(rest, restList)
                    for (i in 0 until rest.length()) {
                        rest.optJSONObject(i)?.optString("entry_id")?.takeIf { it.isNotEmpty() }?.let { fetchedIds.add(it) }
                    }
                    if (wimpl.cacheGeneration == generation) db.insert(restList)
                    fetched += restList.size
                }
                if (!restIsComplete) skippedRows = true
                DateFormatUtils.getServerDateString(oldestDay, -1)
            } else oldestDay
            if (page == SYNC_MAX_PAGES - 1) Log.w(LOG_TAG, "[EntryCacheSync] page cap reached at $endDate")
        }

        if (wimpl.cacheGeneration != generation) return SyncOutcome.Nothing
        // Only a run that saw the whole window, with no row skipped, knows what is gone.
        val sawEverything = complete && !resumed && !skippedRows
        if (sawEverything && fetchedIds.isNotEmpty()) {
            // Before today only: a row booked while this ran may not be in fetchedIds yet.
            val stale = db.allEntrys.filter {
                val d = it.date ?: 0L
                d >= windowStart.timeInMillis && d < todayStart && it.id != null && it.id !in fetchedIds
            }
            stale.forEach { db.remove(it.id) }
            Log.d(LOG_TAG, "[EntryCacheSync] removed ${stale.size} stale rows")
        }
        Log.d(LOG_TAG, "[EntryCacheSync] fetched=$fetched complete=$complete resumed=$resumed")
        return when {
            complete -> SyncOutcome.Done
            fetched > 0 -> SyncOutcome.Unfinished(endDate)
            else -> SyncOutcome.Nothing
        }
    }

    /**
     * The entries of one day older than [oldest] (an entry_date with its number within the
     * day, "20260930.0006"), handed to [onRows] page by page. Paging by days alone loses
     * them when the day has more entries than a page. False when not all of them came.
     */
    private fun fetchRestOfDay(sectionID: String, oldest: String, onRows: (JSONArray) -> Unit): Boolean {
        val day = oldest.substringBefore(".")
        var max = oldest
        repeat(REST_OF_DAY_MAX_PAGES) {
            if (!max.matches(NUMBERED_DATE)) return false
            val path = "?section_id=$sectionID&start_date=$day&end_date=$day&limit=$REST_OF_DAY_PAGE_SIZE&max=$max"
            val json = wimpl.invokeRESTAPI(HTTPMethod.GET, Path.ENTRIES_ALL + path, "") ?: return false
            if (!json.optString("code").startsWith("2")) return false
            wimpl.setRemainedAPICall(json.optString("rest_of_api"))
            val rows = json.optJSONObject("results")?.optJSONArray("rows") ?: return true
            if (rows.length() == 0) return true
            val last = rows.optJSONObject(rows.length() - 1)?.optString("entry_date").orEmpty()
            // Not older than what was asked for: the same page would come again and again.
            if (last >= max) return false
            onRows(rows)
            if (rows.length() < REST_OF_DAY_PAGE_SIZE) return true
            max = last
        }
        return false
    }

    private fun parseRows(rows: JSONArray, out: MutableList<Entry>) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)

            if (0 == row.getString("l_account_id").compareTo("x0", ignoreCase = true) ||
                    0 == row.getString("r_account_id").compareTo("x0", ignoreCase = true)) {
                // omit removed item.
                continue
            }

            // to hide unnecessary entries
            if (row.getString("item").startsWith("Adjusted to close")) {
                continue
            }

            val item = Entry(row)
            val balance = row.optString("total")
            if (balance.isNotEmpty()) {
                item.setBalance(balance)
            }

            out.add(item)
        }
    }

    fun getAllEntries(sectionID: String, latestDate: String, oldestDate: String): Boolean {

        GetAllEntriesTaskThread(sectionID, latestDate, oldestDate, 0).start()
        return true
    }

    fun getAllEntries(sectionID: String, latestDate: String, oldestDate: String, count: Int): Boolean {

        GetAllEntriesTaskThread(sectionID, latestDate, oldestDate, count).start()
        return true
    }


    fun getLatestEntries(sectionID: String, count: Int, noDuplicate: Boolean): Boolean {

        GetLatestEntriesTaskThread(sectionID, count).start()
        return true
    }

    /**
     * With [callback], the result goes to that callback only (on the request thread) and not
     * to the global response listener — for callers that outlive the screen that started the
     * request (the review queue's one-tap confirm).
     */
    fun makeEntry(sectionID: String, date: Long?, left: Account, right: Account,
                  title: String, amount: Double?, memo: String,
                  callback: WimpleImpl.MakeEntryCallback? = null): Boolean {

        PostEntryTaskThread(sectionID, date, left, right, title, amount, memo, callback).start()
        return true
    }

    fun modifyEntry(sectionID: String, entryID: String, date: String, left: Account, right: Account,
                    title: String, amount: Double?, memo: String): Boolean {

        PutEntryTaskThread(sectionID, entryID, date, left, right, title, amount, memo).start()
        return true
    }

    fun removeEntry(sectionID: String, entryID: String): Boolean {

        DeleteEntryTaskThread(sectionID, entryID).start()
        return true
    }

    private inner class GetAllEntriesTaskThread(val sectionID: String, val latestDate: String, val oldestDate: String, val count: Int) : Thread() {

        // Asked of the ledger that was current then; see WimpleImpl.getCacheGeneration.
        private val generation = wimpl.cacheGeneration

        override fun run() {

            try {

                val list = ArrayList<Entry>()
                var path = "?section_id=$sectionID&start_date=$oldestDate&end_date=$latestDate"

                // The comparison used to be the other way round: a requested count was
                // ignored, and a negative one would have been sent as it was.
                path += if (count > 0) {
                    "&limit=$count"
                } else {
                    "&limit=$PAGE_SIZE"
                }

                val json = wimpl.invokeRESTAPI(HTTPMethod.GET, Path.ENTRIES_ALL + path, "")
                if (null == json) {
                    Log.e(LOG_TAG, "[AllEntries] Error response - null returned")
                    wimpl.sm(CommandID.CMD_GET_ENTRIES, 0, 0, list)
                    return
                }

                if (!json.optString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[AllEntries] Error response - " + json.getString("message"))
                    wimpl.sm(CommandID.CMD_GET_ENTRIES, 0, 0, list)

                    val code = Integer.parseInt(json.getString("code"))
                    wimpl.handleRESTErrorResponse(code)
                    return
                }

                wimpl.setRemainedAPICall(json.getString("rest_of_api"))
                if (json.opt("results") is JSONArray) {
                    // An empty list stands for "no rows".
                    wimpl.sm(CommandID.CMD_GET_ENTRIES, 0, WimpleImpl.ENTRIES_NONE, list)
                    return
                }
                val results = json.getJSONObject("results")


                val iterator = results.keys()
                while (iterator.hasNext()) {
                    val type = iterator.next()

                    if (0 != type.compareTo("rows")) {
                        continue
                    }

                    val rows = results.getJSONArray(type)
                    parseRows(rows, list)

                    // A page full of one day's entries: the caller goes on with the day
                    // before, so the rest of this day has to come now.
                    if (count <= 0 && rows.length() >= PAGE_SIZE) {
                        val newest = rows.getJSONObject(0).optString("entry_date")
                        val oldest = rows.getJSONObject(rows.length() - 1).optString("entry_date")
                        if (newest.substringBefore(".") == oldest.substringBefore(".")) {
                            fetchRestOfDay(sectionID, oldest) { parseRows(it, list) }
                        }
                    }
                }

                if (list.isEmpty()) {
                    wimpl.sm(CommandID.CMD_GET_ENTRIES, 0, WimpleImpl.ENTRIES_NONE, list)
                    return
                }

                Log.d(LOG_TAG, "[AllEntries] Providing All Entries from Server")
                if (wimpl.cacheGeneration == generation) wimpl.entryDBHandler.insert(list)
                wimpl.sm(CommandID.CMD_GET_ENTRIES, 1, 0, list)

            } catch (e: JSONException) {
                Log.e(LOG_TAG, "[AllEntries] Error response - null returned")
                wimpl.sm(CommandID.CMD_GET_ENTRIES, 0, 0, ArrayList<Entry>())

            } finally {
                wimpl.getApiAvailableSemaphore("getAllEntries").release()
            }
        }
    }

    private inner class GetLatestEntriesTaskThread(val sectionID: String, val count: Int) : Thread() {

        override fun run() {

            val list = ArrayList<Entry>()
            var path = "?section_id=$sectionID"

            if (count > 0) {
                path += "&limit=$count"
            }

            try {
                val json = wimpl.invokeRESTAPI(HTTPMethod.GET, Path.ENTRIES_LATEST + path, "")
                if (null == json) {
                    Log.e(LOG_TAG, "[LatestEntries] Error response - null returned")
                    wimpl.sm(CommandID.CMD_GET_LATEST_ENTRIES, 0, 0, list)
                    return
                }

                if (!json.optString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[LatestEntries] Error response - " + json.getString("message"))
                    wimpl.sm(CommandID.CMD_GET_LATEST_ENTRIES, 0, 0, list)

                    val code = Integer.parseInt(json.getString("code"))
                    wimpl.handleRESTErrorResponse(code)
                    return
                }

                wimpl.setRemainedAPICall(json.getString("rest_of_api"))
                parseRows(json.getJSONArray("results"), list)
                Log.d(LOG_TAG, "[LatestEntries] Providing Latest Entries from Server")
                wimpl.sm(CommandID.CMD_GET_LATEST_ENTRIES, 1, 0, list)

            } catch (e: JSONException) {
                Log.e(LOG_TAG, "[LatestEntries] Error response - null returned")
                wimpl.sm(CommandID.CMD_GET_LATEST_ENTRIES, 0, 0, ArrayList<Entry>())
            }

        }

    }

    private inner class PostEntryTaskThread(val sectionID: String, val date: Long?, val left: Account, val right: Account,
                                            val title: String, val amount: Double?, val memo: String,
                                            val callback: WimpleImpl.MakeEntryCallback?) : Thread() {

        /** [status] null: no answer, and the entry may be stored (see [RestAPIInvoker.Reply]). */
        private fun report(status: Boolean?, entryDate: String) {
            if (callback != null) callback.onResult(status, entryDate)
            else wimpl.sm(CommandID.CMD_POST_ENTRY, if (status == true) 1 else 0,
                if (status == null) WimpleImpl.POST_ENTRY_UNKNOWN else 0, entryDate)
        }

        override fun run() {

            // Once the request is out, a broken answer no longer means "not stored".
            var sent = false
            try {
                val path = buildEntryPostParams(sectionID, date!!, left, right, title, amount, memo)

                sent = true
                val reply = wimpl.invokeRESTAPIReply(HTTPMethod.POST, Path.ENTRIES_LATEST, path)
                val json = reply.json
                if (null == json) {
                    Log.e(LOG_TAG, "[PostEntry] Error response - null returned")
                    report(if (reply.maybeDelivered) null else false, "")
                    return
                }

                if (!json.optString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[PostEntry] Error response - " + json.optString("message"))
                    report(false, "")
                    return
                }

                wimpl.setRemainedAPICall(json.getString("rest_of_api"))
                val results = json.getJSONArray("results")
                val row = results.getJSONObject(0)

                Log.d(LOG_TAG, "[PostEntry] Providing response")
                report(true, row.getString("entry_date"))

            } catch (e: JSONException) {
                // A 2xx answer we can't read: Whooing took the request.
                Log.e(LOG_TAG, "[PostEntry] unreadable answer")
                report(null, "")
            } catch (t: Throwable) {
                // A callback caller must always hear back, or its row stays "booking" forever.
                Log.e(LOG_TAG, "[PostEntry] unexpected failure", t)
                report(if (sent) null else false, "")
            }

        }
    }

    private inner class PutEntryTaskThread(val sectionID: String, val entryID: String, val date: String, val left: Account, val right: Account,
                                           val title: String, val amount: Double?, val memo: String) : Thread() {

        override fun run() {

            val path = buildEntryPutParams(sectionID, date, left, right, title, amount, memo)

            //Log.d(LOG_TAG, path);

            val json = wimpl.invokeRESTAPI(HTTPMethod.PUT, Path.ENTRIES_MODIFY + entryID + ".json_array", path)
            if (null == json) {
                Log.e(LOG_TAG, "[PutEntry] Error response - null returned")
                wimpl.sm(CommandID.CMD_PUT_ENTRY, 0, 0, Entry())
                return
            }

            try {
                if (!json.optString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[PutEntry] Error response -  - " + json.getString("message"))
                    wimpl.sm(CommandID.CMD_PUT_ENTRY, 0, 0, Entry())
                    return
                }

                wimpl.setRemainedAPICall(json.getString("rest_of_api"))
                val row = json.getJSONObject("results")

                val item = Entry(row)

                Log.d(LOG_TAG, "[PutEntry] Providing response")
                wimpl.sm(CommandID.CMD_PUT_ENTRY, 1, 0, item)

            } catch (e: JSONException) {
                Log.e(LOG_TAG, "[PutEntry] Error response - null returned")
                wimpl.sm(CommandID.CMD_PUT_ENTRY, 0, 0, Entry())
            }

        }
    }

    private inner class DeleteEntryTaskThread constructor(val sectionID: String, val entryID: String) : Thread() {

        override fun run() {

            Log.d(LOG_TAG, "[DeleteEntry] sectionID=$sectionID, entryID=$entryID")
            val json = wimpl.invokeRESTAPI(HTTPMethod.DELETE, Path.ENTRIES_REMOVE + entryID + "/" + sectionID + ".json", "")
            if (null == json) {
                Log.e(LOG_TAG, "[DeleteEntry] Error response - null returned")
                wimpl.sm(CommandID.CMD_DELETE_ENTRY, 0, 0, "")
                return
            }

            try {
                if (!json.optString("code").startsWith("2")) {
                    Log.e(LOG_TAG, "[DeleteEntry] Error response -  - " + json.get("message").toString())
                    wimpl.sm(CommandID.CMD_DELETE_ENTRY, 0, 0, "")
                    return
                }

                Log.d(LOG_TAG, "[DeleteEntry] Providing response")
                wimpl.entryDBHandler.remove(entryID)
                wimpl.sm(CommandID.CMD_DELETE_ENTRY, 1, 0, entryID)

            } catch (e: JSONException) {
                Log.e(LOG_TAG, "[DeleteEntry] Error response - null returned")
                wimpl.sm(CommandID.CMD_DELETE_ENTRY, 0, 0, "")
            }

        }
    }

    companion object {

        private const val LOG_TAG = "EntryManager"

        /** How long the local entry cache keeps rows (classifier candidate pool). */
        const val CACHE_MONTHS = 3
        const val KEY_SYNC_AT = "pref_entryCacheSyncAt"
        private const val SYNC_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
        private const val SYNC_MAX_PAGES = 15
        private const val PAGE_SIZE = 40
        /** The most rows the server gives in one answer. */
        private const val REST_OF_DAY_PAGE_SIZE = 100
        private const val REST_OF_DAY_MAX_PAGES = 5
        private val NUMBERED_DATE = Regex("\\d{8}\\.\\d+")
        private const val RETRY_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val KEY_SYNC_ATTEMPT_AT = "pref_entryCacheSyncAttemptAt"
        private const val KEY_SYNC_RESUME_END = "pref_entryCacheSyncResumeEnd"
        private val syncRunning = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun buildEntryPostParams(
            sectionID: String,
            date: Long,
            left: Account,
            right: Account,
            title: String,
            amount: Double?,
            memo: String
        ): String {
            val dateString = DateFormatUtils.getServerDateFormat().format(Date(date))
            val entry = JSONObject().apply {
                put("entry_date", dateString.toIntOrNull() ?: dateString)
                put("l_account", left.what)
                put("l_account_id", left.id)
                put("r_account", right.what)
                put("r_account_id", right.id)
                put("item", title)
                put("money", BigDecimal(formatMoney(amount)))
                put("memo", memo)
            }

            return formEncode(
                "section_id" to sectionID,
                "data_type" to "json",
                "entries" to JSONArray().put(entry).toString()
            )
        }

        private fun buildEntryPutParams(
            sectionID: String,
            date: String,
            left: Account,
            right: Account,
            title: String,
            amount: Double?,
            memo: String
        ): String {
            val params = mutableListOf(
                "section_id" to sectionID,
                "data_type" to "json",
                "entry_date" to date,
                "l_account" to left.what,
                "l_account_id" to left.id,
                "r_account" to right.what,
                "r_account_id" to right.id,
                "item" to title,
                "money" to formatMoney(amount),
                // Sent also when empty: left out, a memo deleted in the form stayed on the entry.
                "memo" to memo
            )
            return formEncode(*params.toTypedArray())
        }

        private fun formEncode(vararg params: Pair<String, String>): String =
            params.joinToString("&") { (key, value) ->
                "${urlEncode(key)}=${urlEncode(value)}"
            }

        // The amount as the server reads it: a dot for the decimals and plain digits, whatever
        // the phone's language. A German or French phone wrote "12000,0000", which the
        // server does not take as a number.
        @VisibleForTesting
        internal fun formatMoney(amount: Double?): String =
            String.format(Locale.US, "%.4f", amount ?: 0.0)

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8")
    }
}
