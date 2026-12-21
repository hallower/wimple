package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Local review queue for bank notifications. Sits in parallel to [BankNotifications] which
 * forwards captured notifications to Whooing's `outside.json` endpoint — items here are NOT
 * auto-forwarded; the user reviews and confirms each one inside Wimple, and the confirmed
 * entry is created via the normal `WimpleImpl.makeEntry()` path.
 *
 * Storage is a single JSONArray under [PREFS_NAME] / [KEY_QUEUE_JSON]. Each item carries a
 * stable [ReviewItem.id] so the UI can target removals after async classification — index-
 * based removal would race with new notifications arriving while the review screen is open.
 */
object LocalReviewQueue {

    private const val LOG_TAG = "LocalReviewQueue"
    private const val PREFS_NAME = "wimple.localreview"
    private const val KEY_QUEUE_JSON = "queue_json"
    private const val KEY_DROPPED_COUNT = "dropped_count"

    /**
     * What was queued lately, by app, post time and wording: a repost of a notification
     * already booked or dismissed (no longer in the queue) is not queued again, where it
     * could be booked a second time. Kept to [MAX_SEEN].
     */
    private const val KEY_SEEN_JSON = "seen_json"
    private const val MAX_SEEN = 600

    /**
     * The most rows kept waiting. The whole queue is one stored JSON text, read and rewritten
     * on every change, so a queue nobody looks at must stop growing somewhere. Past this the
     * oldest rows make room for new ones; [takeDroppedCount] lets the screen say so.
     */
    const val MAX_ITEMS = 300

    data class ReviewItem(
        val id: String,
        val time: Long,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        /**
         * Cached classifier output for this row, persisted so we don't re-run AI inference
         * every time the user re-enters the review screen. Stored as opaque JSON shaped by
         * `BankNotificationClassifier` — null until classification has run, blank string if
         * classification was attempted but produced an unparseable result.
         */
        val classificationJson: String? = null,
        /**
         * Set while a one-tap confirm for this row is being sent to Whooing (epoch millis of
         * the request). Cleared on a failed response; the row is removed on success. A row
         * that still carries it after the process died, or long after the request, may or
         * may not have been booked — see [ConfirmBookings.stateOf].
         */
        val bookingAt: Long? = null
    )

    /** Result of [add]: queue size after the call + whether this call actually persisted a new entry. */
    data class AddResult(val count: Int, val added: Boolean)

    @Synchronized
    fun add(ctx: Context, pkg: String, appLabel: String, title: String, text: String,
            time: Long = System.currentTimeMillis()): AddResult {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)

        // Dedupe identical-to-last — same rationale as BankNotifications: Android can repost the
        // same notification on panel expand/collapse / OEM quirks, and we don't want the user
        // to see two identical review cards. Only shortly after it: later, the same wording
        // is a second, identical transaction, which used to be dropped.
        val last = if (arr.length() > 0) arr.optJSONObject(arr.length() - 1) else null
        if (last != null && sameNotification(last, pkg, title, text) &&
            Math.abs(time - last.optLong("t")) < BankNotifications.REPOST_WINDOW_MS) {
            Log.d(LOG_TAG, "[add] duplicate of last queued entry (pkg=$pkg), skipping")
            return AddResult(arr.length(), added = false)
        }
        val seenKey = "$pkg|$time|${(title + "\u0000" + text).hashCode()}"
        val seen = try {
            JSONArray(prefs.getString(KEY_SEEN_JSON, "[]") ?: "[]")
        } catch (e: org.json.JSONException) {
            JSONArray()
        }
        if ((0 until seen.length()).any { seen.optString(it) == seenKey }) {
            Log.d(LOG_TAG, "[add] repost of a notification already handled (pkg=$pkg), skipping")
            return AddResult(arr.length(), added = false)
        }
        // A repost keeps the original post time, so the same notification with the same time
        // anywhere in the queue is the same notification, even after others arrived in
        // between. A new transaction that happens to read the same is posted at another time.
        if (isRepost(arr, pkg, title, text, time)) {
            Log.d(LOG_TAG, "[add] repost of a queued entry (pkg=$pkg), skipping")
            return AddResult(arr.length(), added = false)
        }

        val obj = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("t", time)
            put("p", pkg)
            put("label", appLabel)
            put("title", title)
            put("text", text)
        }
        arr.put(obj)
        val kept = dropOldestBeyondLimit(arr)
        val dropped = arr.length() - kept.length()
        seen.put(seenKey)
        val seenKept = JSONArray()
        for (i in maxOf(0, seen.length() - MAX_SEEN) until seen.length()) seenKept.put(seen.optString(i))
        val edit = prefs.edit()
            .putString(KEY_QUEUE_JSON, kept.toString())
            .putString(KEY_SEEN_JSON, seenKept.toString())
        if (dropped > 0) {
            edit.putInt(KEY_DROPPED_COUNT, prefs.getInt(KEY_DROPPED_COUNT, 0) + dropped)
            Log.w(LOG_TAG, "[add] queue full, dropped the oldest $dropped")
        }
        edit.apply()

        // The title carries amounts and names: debug builds only, like BankNotifications' logs.
        if (kr.blogspot.charlie0301.wimple.BuildConfig.DEBUG) {
            Log.d(LOG_TAG, "[add] queued pkg=$pkg label='$appLabel' title='$title' (count=${kept.length()})")
        } else {
            Log.d(LOG_TAG, "[add] queued pkg=$pkg (count=${kept.length()})")
        }
        return AddResult(kept.length(), added = true)
    }

    private fun sameNotification(o: JSONObject?, pkg: String, title: String, text: String): Boolean =
        o != null && o.optString("p") == pkg && o.optString("title") == title && o.optString("text") == text

    private fun isRepost(arr: JSONArray, pkg: String, title: String, text: String, time: Long): Boolean {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o != null && o.optLong("t") == time && sameNotification(o, pkg, title, text)) return true
        }
        return false
    }

    /**
     * [arr] cut down to [MAX_ITEMS] by leaving out the oldest rows. A row whose booking is on
     * its way to the server is never left out: its answer still has to find it.
     */
    private fun dropOldestBeyondLimit(arr: JSONArray): JSONArray {
        var excess = arr.length() - MAX_ITEMS
        if (excess <= 0) return arr
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (excess > 0 && !o.has("booking")) {
                excess--
                continue
            }
            kept.put(o)
        }
        return kept
    }

    /**
     * How many rows were dropped for lack of room since this was last asked; asking resets
     * it, so the screen tells the user once.
     */
    @Synchronized
    fun takeDroppedCount(ctx: Context): Int {
        val prefs = prefs(ctx)
        val dropped = prefs.getInt(KEY_DROPPED_COUNT, 0)
        if (dropped > 0) prefs.edit().remove(KEY_DROPPED_COUNT).apply()
        return dropped
    }

    fun getAll(ctx: Context): List<ReviewItem> = arrayToList(loadArray(prefs(ctx)))

    fun count(ctx: Context): Int = loadArray(prefs(ctx)).length()

    /**
     * Cheap existence check used by the classification pass to skip rows the user has
     * dismissed mid-pass. Without this the snapshot-driven loop would still run inference
     * on a dismissed row, then no-op on setClassification — wasted model time on a row
     * that's already gone from the UI.
     */
    /** The row with this id as stored now, or null once it is gone. */
    fun find(ctx: Context, id: String): ReviewItem? = getAll(ctx).firstOrNull { it.id == id }

    /** Name of the preference file, for callers that watch the queue for changes. */
    const val PREFS_FILE = PREFS_NAME

    fun exists(ctx: Context, id: String): Boolean {
        val arr = loadArray(prefs(ctx))
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("id") == id) return true
        }
        return false
    }

    /**
     * Persist a classifier result for the given queue item. No-op if the id is no longer in
     * the queue (e.g., user dismissed the row mid-classify). Pass empty string to mark
     * "classification attempted but failed" — this still counts as classified for resume
     * skip logic, so we don't loop on rows that consistently produce malformed output.
     */
    @Synchronized
    fun setClassification(ctx: Context, id: String, classificationJson: String): Boolean {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                o.put("classification", classificationJson)
                changed = true
                break
            }
        }
        if (changed) prefs.edit().putString(KEY_QUEUE_JSON, arr.toString()).apply()
        return changed
    }

    /**
     * Drop the cached classification for the given queue id so the next pass re-runs
     * inference from scratch. Used by the review screen's retry button when the user wants
     * another shot on an UNPARSED / ERROR row (e.g., AICore was warming up on first try, or
     * cached extracts/mappings have grown since). No-op if the id is no longer in the queue.
     */
    @Synchronized
    fun resetClassification(ctx: Context, id: String): Boolean {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                if (o.has("classification")) {
                    o.remove("classification")
                    changed = true
                }
                break
            }
        }
        if (changed) prefs.edit().putString(KEY_QUEUE_JSON, arr.toString()).apply()
        return changed
    }

    /**
     * Drops the cached classification of every row. A classification names accounts by id,
     * and ids belong to one ledger: after a switch of ledger the rows are read again against
     * the new ledger's accounts. The notifications themselves stay.
     */
    @Synchronized
    fun resetAllClassifications(ctx: Context): Int {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)
        var changed = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.has("classification")) {
                o.remove("classification")
                changed++
            }
        }
        if (changed > 0) prefs.edit().putString(KEY_QUEUE_JSON, arr.toString()).apply()
        return changed
    }

    /** Mark [id] as being booked (at [at]) or, with null, clear the mark. */
    @Synchronized
    fun setBooking(ctx: Context, id: String, at: Long?): Boolean {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                if (at != null) o.put("booking", at) else o.remove("booking")
                changed = true
                break
            }
        }
        if (changed) prefs.edit().putString(KEY_QUEUE_JSON, arr.toString()).apply()
        return changed
    }

    @Synchronized
    fun removeById(ctx: Context, id: String): Boolean {
        val prefs = prefs(ctx)
        val arr = loadArray(prefs)
        val newArr = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                removed = true
            } else {
                newArr.put(o)
            }
        }
        if (removed) {
            prefs.edit().putString(KEY_QUEUE_JSON, newArr.toString()).apply()
        }
        return removed
    }

    @Synchronized
    fun clear(ctx: Context) {
        prefs(ctx).edit().putString(KEY_QUEUE_JSON, "[]").remove(KEY_DROPPED_COUNT).remove(KEY_SEEN_JSON).apply()
    }

    // -------------------- Internals --------------------

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadArray(prefs: SharedPreferences): JSONArray {
        val raw = prefs.getString(KEY_QUEUE_JSON, "[]") ?: "[]"
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun arrayToList(arr: JSONArray): List<ReviewItem> {
        val out = ArrayList<ReviewItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // optString returns "" when the key is absent; preserve null vs "attempted-failed"
            // (empty string) distinction so the classifier can skip already-tried rows.
            val classification = if (o.has("classification")) o.optString("classification") else null
            out.add(
                ReviewItem(
                    id = o.optString("id"),
                    time = o.optLong("t"),
                    packageName = o.optString("p"),
                    appLabel = o.optString("label"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    classificationJson = classification,
                    bookingAt = if (o.has("booking")) o.optLong("booking") else null
                )
            )
        }
        return out
    }
}
