package kr.blogspot.charlie0301.wimple

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.widget.RemoteViews
import kr.blogspot.charlie0301.wimple.impl.RestAPIInvoker
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs

/**
 * Home-screen widget showing daily income / expense / net for one month.
 *
 * Render path is intentionally cache-first to keep the widget from flicker-
 * looping in launchers that reapply RemoteViews on partial updates:
 *   1. [renderWidget] always paints from the per-widget JSON cache in
 *      SharedPreferences. If the cache is missing the cells stay empty and
 *      the empty view shows a "loading" hint.
 *   2. [MonthlySummaryWidgetService.Factory] is also pure cache-read; the
 *      adapter rebinds that the framework triggers cost a single SharedPrefs
 *      read instead of an HTTP call, so they don't propagate.
 *   3. Network fetches run only when explicitly requested — first paint with
 *      no cache, the refresh button, or stepping into a month we haven't
 *      cached yet — and run on a background thread inside [triggerFetch].
 *      On completion we write the cache and call [renderWidget] +
 *      [AppWidgetManager.notifyAppWidgetViewDataChanged] once each, then
 *      stop. No partiallyUpdateAppWidget anywhere, so no rebind cascade.
 */
class MonthlySummaryWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        // The update broadcast can be sent by any app, with any ids: only widgets that are
        // really ours are painted and fetched for.
        val ours = ownWidgetIds(context, appWidgetManager)
        for (id in appWidgetIds) {
            if (id in ours) showMonth(context, appWidgetManager, id)
        }
    }

    /**
     * Paints the widget's month from the cache and fetches it when there is none: the
     * first paint, a month not seen yet, or the first paint of a new month (the widget is
     * updated by the system now and then, so the month changes on its own).
     */
    private fun showMonth(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
        renderWidget(ctx, mgr, widgetId)
        val (year, month) = computeYearMonth(ctx, widgetId)
        val cache = readCache(ctx, widgetId, year, month)
        // Also fetched again when an entry was booked, changed or deleted in the app since
        // the month was fetched: the widget showed the month as of its first fetch. It is
        // fetched once, a moment after the booking (see onEntriesChanged), or at the next
        // update or tap.
        if (cache == null || cache.ts < entriesChangedAt(ctx)) {
            triggerFetch(ctx, widgetId)
        } else {
            mgr.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_day_grid)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val widgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

        val mgr = AppWidgetManager.getInstance(context)
        if (widgetId !in ownWidgetIds(context, mgr)) return
        when (intent.action) {
            ACTION_PREV_MONTH -> {
                shiftMonthOffset(context, widgetId, -1)
                setStatus(context, widgetId, STATUS_NONE)
                showMonth(context, mgr, widgetId)
            }
            ACTION_NEXT_MONTH -> {
                shiftMonthOffset(context, widgetId, 1)
                setStatus(context, widgetId, STATUS_NONE)
                showMonth(context, mgr, widgetId)
            }
            ACTION_REFRESH -> {
                // The month on show stays until the new one has really arrived: a refresh
                // without network or quota used to replace it with nothing.
                setStatus(context, widgetId, STATUS_NONE)
                renderWidget(context, mgr, widgetId)
                triggerFetch(context, widgetId)
            }
            ACTION_GOTO_TODAY -> {
                // Reset offset to 0 (current month). If user was already on
                // current month, this is a no-op render — the cache hit means
                // no network call.
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(monthOffsetKey(widgetId), 0)
                    .apply()
                setStatus(context, widgetId, STATUS_NONE)
                showMonth(context, mgr, widgetId)
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        // Resize signal — recompute text sizes and repaint. Cache stays valid
        // (data didn't change), so the GridView reload is a pure SharedPrefs read.
        renderWidget(context, appWidgetManager, appWidgetId)
        appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetId, R.id.widget_day_grid)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        for (id in appWidgetIds) {
            editor.remove(monthOffsetKey(id))
            editor.remove(daySizeKey(id))
            editor.remove(amountSizeKey(id))
            editor.remove(cellWidthKey(id))
            editor.remove(rowPadKey(id))
            editor.remove(statusKey(id))
            // Clear all cached months for this widget id.
            for (key in prefs.all.keys) {
                if (key.startsWith("widget_data_${id}_")) editor.remove(key)
            }
        }
        editor.apply()
    }

    private fun shiftMonthOffset(ctx: Context, widgetId: Int, delta: Int) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val newOffset = prefs.getInt(monthOffsetKey(widgetId), 0) + delta
        prefs.edit().putInt(monthOffsetKey(widgetId), newOffset).apply()
    }

    /**
     * Paints the entire widget surface (header text + click intents + adapter
     * intent + footer totals + empty-view text) from the cache for the
     * currently-selected month. Safe to call from any thread because
     * [AppWidgetManager.updateAppWidget] is thread-safe and never triggers
     * its own re-fetch — the GridView's [Factory.onDataSetChanged] only does
     * cache reads.
     */
    private fun renderWidget(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
        val views = RemoteViews(ctx.packageName, R.layout.widget_monthly_summary)

        // Compute responsive text sizes from the host's allocated dimensions
        // and persist the cell sizes so the GridView Factory can pick them up
        // when it inflates each cell.
        val sizes = computeAndStoreSizes(ctx, mgr, widgetId)

        val (year, month) = computeYearMonth(ctx, widgetId)
        views.setTextViewText(
            R.id.widget_month_label,
            ctx.getString(R.string.widget_month_label, year, month)
        )
        views.setTextViewTextSize(
            R.id.widget_month_label,
            TypedValue.COMPLEX_UNIT_SP,
            sizes.monthLabel
        )
        views.setTextViewTextSize(
            R.id.widget_total_income,
            TypedValue.COMPLEX_UNIT_SP,
            sizes.footer
        )
        views.setTextViewTextSize(
            R.id.widget_total_expense,
            TypedValue.COMPLEX_UNIT_SP,
            sizes.footer
        )
        views.setTextViewTextSize(
            R.id.widget_total_net,
            TypedValue.COMPLEX_UNIT_SP,
            sizes.footer
        )
        views.setTextViewTextSize(
            R.id.widget_empty_view,
            TypedValue.COMPLEX_UNIT_SP,
            sizes.footer
        )

        views.setOnClickPendingIntent(
            R.id.widget_btn_prev,
            broadcastPendingIntent(ctx, widgetId, ACTION_PREV_MONTH)
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_next,
            broadcastPendingIntent(ctx, widgetId, ACTION_NEXT_MONTH)
        )
        views.setOnClickPendingIntent(
            R.id.widget_btn_refresh,
            broadcastPendingIntent(ctx, widgetId, ACTION_REFRESH)
        )
        // Tap the month label to jump back to the current month.
        views.setOnClickPendingIntent(
            R.id.widget_month_label,
            broadcastPendingIntent(ctx, widgetId, ACTION_GOTO_TODAY)
        )

        // Encoding the widgetId into the intent's data Uri is what makes the
        // platform cache one factory per widget instead of sharing a single
        // factory across every placed widget.
        val serviceIntent = Intent(ctx, MonthlySummaryWidgetService::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
        }
        views.setRemoteAdapter(R.id.widget_day_grid, serviceIntent)
        views.setEmptyView(R.id.widget_day_grid, R.id.widget_empty_view)

        val cache = readCache(ctx, widgetId, year, month)
        when {
            cache == null -> {
                // No month to show: it is being fetched, or the last fetch said why not.
                val note = when (status(ctx, widgetId)) {
                    STATUS_LOGIN -> R.string.widget_login_required
                    STATUS_FAILED -> R.string.widget_fetch_failed
                    else -> R.string.widget_loading
                }
                views.setTextViewText(R.id.widget_empty_view, ctx.getString(note))
                views.setTextViewText(R.id.widget_total_income, "")
                views.setTextViewText(R.id.widget_total_expense, "")
                views.setTextViewText(R.id.widget_total_net, "")
            }
            else -> {
                views.setTextViewText(
                    R.id.widget_empty_view,
                    ctx.getString(R.string.widget_no_data)
                )
                views.setTextViewText(
                    R.id.widget_total_income,
                    ctx.getString(
                        R.string.widget_total_income,
                        formatCompact(cache.totalIncome)
                    )
                )
                views.setTextViewText(
                    R.id.widget_total_expense,
                    ctx.getString(
                        R.string.widget_total_expense,
                        formatCompact(-cache.totalExpense)
                    )
                )
                views.setTextViewText(
                    R.id.widget_total_net,
                    ctx.getString(
                        R.string.widget_total_net,
                        formatCompact(cache.totalIncome - cache.totalExpense)
                    )
                )
            }
        }

        mgr.updateAppWidget(widgetId, views)
    }

    /**
     * Background-thread network fetch + cache write. Once cache is populated
     * we repaint the chrome ([renderWidget]) so the footer totals update,
     * then ping the GridView so the [Factory] reloads cells from the new
     * cache. Both calls are one-shot; no broadcast loop possible.
     */
    private fun triggerFetch(ctx: Context, widgetId: Int) {
        val appCtx = ctx.applicationContext
        val (year, month) = computeYearMonth(appCtx, widgetId)
        // One fetch per widget and month at a time, however often refresh is tapped. The
        // epoch is part of it: a fetch for the account or ledger just left must not hold
        // off the new one's (it ends without painting, and the widget stayed on "loading").
        val epoch = dataEpoch
        val key = "$epoch:$widgetId:$year:$month"
        if (!fetching.add(key)) return
        Thread {
            try {
                Log.d(LOG_TAG, "[trigger] widgetId=$widgetId fetching $year-$month")
                val result = fetchMonth(appCtx, year, month)
                // The account or the ledger changed meanwhile: this answer is the old one's.
                if (epoch != dataEpoch) return@Thread
                // The widget was removed meanwhile: nothing is kept for it.
                if (widgetId !in ownWidgetIds(appCtx, AppWidgetManager.getInstance(appCtx))) return@Thread
                when (result) {
                    is FetchResult.Month -> {
                        writeCache(appCtx, widgetId, year, month, result.data)
                        setStatus(appCtx, widgetId, STATUS_NONE)
                    }
                    // Nothing is stored for a fetch that could not run or did not finish:
                    // the month the widget had stays, and the next try starts clean.
                    FetchResult.NotSignedIn -> setStatus(appCtx, widgetId, STATUS_LOGIN)
                    FetchResult.Failed -> setStatus(appCtx, widgetId, STATUS_FAILED)
                }
                val mgr = AppWidgetManager.getInstance(appCtx)
                renderWidget(appCtx, mgr, widgetId)
                mgr.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_day_grid)
                Log.d(LOG_TAG, "[trigger] widgetId=$widgetId done $year-$month")
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "[trigger] widgetId=$widgetId failed", t)
            } finally {
                fetching.remove(key)
            }
        }.start()
    }

    /**
     * Reads the host-allocated dimensions for [widgetId] and derives sp text
     * sizes so the calendar text scales as the user resizes the widget. The
     * cell-level sizes (day / amount) are persisted so [MonthlySummaryWidgetService.Factory]
     * can apply them per cell without re-reading the widget options itself.
     *
     * The sizes themselves come from [sizesFor].
     */
    private fun computeAndStoreSizes(ctx: Context, mgr: AppWidgetManager, widgetId: Int): WidgetSizes {
        val opts = mgr.getAppWidgetOptions(widgetId)
        // MIN_WIDTH/MIN_HEIGHT are the portrait baseline (smallest dimension
        // the host will ever lay us out with). Using both keeps text fitting
        // when the device rotates to portrait without re-firing the options
        // change.
        val minWidthDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250).toFloat()
        val minHeightDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 250).toFloat()
        val (year, month) = computeYearMonth(ctx, widgetId)
        val sizes = sizesFor(minWidthDp, minHeightDp, rowsOf(year, month), ctx.resources.configuration.fontScale)

        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(daySizeKey(widgetId), sizes.day)
            .putFloat(amountSizeKey(widgetId), sizes.amount)
            .putFloat(cellWidthKey(widgetId), cellWidthDp(minWidthDp))
            .putFloat(rowPadKey(widgetId), sizes.rowPadDp)
            .apply()

        return sizes
    }

    private fun broadcastPendingIntent(ctx: Context, widgetId: Int, action: String): PendingIntent {
        val intent = Intent(ctx, MonthlySummaryWidgetProvider::class.java).apply {
            this.action = action
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            // Unique data Uri per (widgetId, action) so PendingIntent.getBroadcast
            // returns distinct intents instead of folding them all into one.
            data = Uri.parse("wimple-widget://$widgetId/$action")
        }
        return PendingIntent.getBroadcast(
            ctx,
            widgetId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val PREFS_NAME = "widget_monthly_summary"
        const val ACTION_PREV_MONTH = "kr.blogspot.charlie0301.wimple.widget.PREV_MONTH"
        const val ACTION_NEXT_MONTH = "kr.blogspot.charlie0301.wimple.widget.NEXT_MONTH"
        const val ACTION_REFRESH = "kr.blogspot.charlie0301.wimple.widget.REFRESH"
        const val ACTION_GOTO_TODAY = "kr.blogspot.charlie0301.wimple.widget.GOTO_TODAY"

        private const val LOG_TAG = "MonthlySummaryWidget"

        // ---------- per-widget month state ----------

        private const val STATUS_NONE = ""
        private const val STATUS_LOGIN = "login"
        private const val STATUS_FAILED = "failed"

        private val fetching: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** Counts up when the account or the ledger changes; see [onSessionChanged]. */
        @Volatile
        private var dataEpoch = 0

        private sealed class FetchResult {
            class Month(val data: MonthlyCacheData) : FetchResult()
            object NotSignedIn : FetchResult()
            object Failed : FetchResult()
        }

        private const val KEY_ENTRIES_CHANGED_AT = "entries_changed_at"

        private fun entriesChangedAt(ctx: Context): Long =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getLong(KEY_ENTRIES_CHANGED_AT, 0L)

        /** The app booked, changed or deleted an entry: the months on show are fetched again. */
        @JvmStatic
        fun onEntriesChanged(ctx: Context) {
            val app = ctx.applicationContext
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putLong(KEY_ENTRIES_CHANGED_AT, System.currentTimeMillis()).apply()
            // Placed widgets are fetched again a moment later, once for several bookings in
            // a row (a queue confirmed in one go). Waiting for the next hourly update left
            // the widget without the entry the user had just booked.
            refreshHandler.removeCallbacksAndMessages(REFRESH_TOKEN)
            refreshHandler.postAtTime({ refreshPlacedWidgets(app) }, REFRESH_TOKEN,
                android.os.SystemClock.uptimeMillis() + REFRESH_DELAY_MS)
        }

        private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private val REFRESH_TOKEN = Any()
        private const val REFRESH_DELAY_MS = 3000L

        private fun refreshPlacedWidgets(app: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = ownWidgetIds(app, mgr)
                if (ids.isNotEmpty()) MonthlySummaryWidgetProvider().onUpdate(app, mgr, ids.toIntArray())
            } catch (e: RuntimeException) {
                Log.e(LOG_TAG, "[entries] widgets not refreshed", e)
            }
        }

        private fun statusKey(id: Int) = "widget_${id}_status"

        private fun status(ctx: Context, widgetId: Int): String =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(statusKey(widgetId), STATUS_NONE) ?: STATUS_NONE

        private fun setStatus(ctx: Context, widgetId: Int, status: String) {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(statusKey(widgetId), status).apply()
        }

        private fun ownWidgetIds(ctx: Context, mgr: AppWidgetManager): Set<Int> = try {
            mgr.getAppWidgetIds(android.content.ComponentName(ctx, MonthlySummaryWidgetProvider::class.java))
                ?.toSet() ?: emptySet()
        } catch (e: RuntimeException) {
            emptySet()
        }

        /**
         * The account or the ledger is another one now (logout, a revoked login, a switch
         * of ledger): the months stored are the old one's. They are dropped and every
         * widget is painted anew, which fetches the new ledger's month or, signed out,
         * says so. The widget used to keep the previous account's figures on the home
         * screen until refresh was tapped month by month.
         */
        @JvmStatic
        fun onSessionChanged(ctx: Context) {
            try {
                val app = ctx.applicationContext
                dataEpoch++
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val editor = prefs.edit()
                for (key in prefs.all.keys) {
                    if (key.startsWith("widget_data_") || key.endsWith("_status")) editor.remove(key)
                }
                editor.apply()
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = ownWidgetIds(app, mgr)
                if (ids.isNotEmpty()) MonthlySummaryWidgetProvider().onUpdate(app, mgr, ids.toIntArray())
            } catch (e: RuntimeException) {
                Log.e(LOG_TAG, "[session] widgets not refreshed", e)
            }
        }

        private fun monthOffsetKey(id: Int) = "widget_${id}_month_offset"
        private fun daySizeKey(id: Int) = "widget_${id}_day_size"
        private fun amountSizeKey(id: Int) = "widget_${id}_amount_size"
        private fun cellWidthKey(id: Int) = "widget_${id}_cell_width"
        private fun rowPadKey(id: Int) = "widget_${id}_row_pad"

        /** Extra padding above and below a day cell in dp, as last computed for this widget. */
        fun rowPad(ctx: Context, widgetId: Int): Float =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat(rowPadKey(widgetId), 0f)

        data class WidgetSizes(
            val day: Float,
            val amount: Float,
            val monthLabel: Float,
            val footer: Float,
            /** Extra padding above and below each cell (dp), to spread the rows over a high widget. */
            val rowPadDp: Float = 0f
        )

        /** A line of text is this much higher than its text size (measured: 1.26). */
        private const val LINE_HEIGHT = 1.3f
        /** Padding of a day cell, both sides together. */
        private const val CELL_PADDING_DP = 6f
        /** Width of a digit, a sign or a point, in text sizes. */
        private const val NARROW_EM = 0.58f
        /**
         * Launchers report more height than they give: a Galaxy S20+ said 494dp for a
         * widget it drew 464dp high.
         */
        private const val HOST_HEIGHT_SHARE = 0.93f

        /** Weeks the month takes in a grid that starts on Sunday: four to six. */
        fun rowsOf(year: Int, month: Int): Int {
            val first = Calendar.getInstance().apply { clear(); set(year, month - 1, 1) }
            val leading = first.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY
            return (leading + first.getActualMaximum(Calendar.DAY_OF_MONTH) + 6) / 7
        }

        /** 7 cells + 6×1dp grid gap + 12dp root padding. */
        fun cellWidthDp(widgetWidthDp: Float): Float = ((widgetWidthDp - 18f) / 7f).coerceAtLeast(20f)

        /** Width of [text] in text sizes: Korean units are about twice as wide as digits. */
        fun textEm(text: String): Float =
            text.sumOf { (if (it.code >= 0x2E80) 1.0 else NARROW_EM.toDouble()) }.toFloat()

        /**
         * Text sizes (sp) for a widget of this size showing a month of [rows] weeks: the
         * smaller of what the cell's width and the row's height allow.
         *  - **width**: "+100만" must fit into a cell.
         *  - **height**: a cell stacks four lines (day, income, expense, net) and all
         *    [rows] must fit between the header and the footer. The lines were counted
         *    at their text size, the header at 36dp for 48dp icons, and six rows were
         *    always drawn: the last week of the month was cut off.
         */
        fun sizesFor(widthDp: Float, heightDp: Float, rows: Int, fontScale: Float): WidgetSizes {
            val scale = fontScale.coerceAtLeast(0.5f)
            // Header / footer are bound by total widget width, not cell width.
            val monthLabel = (widthDp / 18f).coerceIn(14f, 24f)
            val footer = (widthDp / 25f).coerceIn(11f, 18f)

            // Header icons 48dp, weekday row 13sp, footer, 12dp padding and three 2dp margins.
            val chromeDp = 48f + (13f + footer) * LINE_HEIGHT * scale + 18f
            val gridHeightDp = (heightDp * HOST_HEIGHT_SHARE - chromeDp).coerceAtLeast(60f)
            val rowHeightDp = (gridHeightDp - (rows - 1)) / rows

            val amountByWidth = (cellWidthDp(widthDp) - CELL_PADDING_DP) / textEm("+100만") / scale
            // Day at 1.4× the amount plus three amounts: 4.4 amount lines and the padding.
            val amountByHeight = (rowHeightDp - CELL_PADDING_DP) / (4.4f * LINE_HEIGHT) / scale
            val amount = minOf(amountByWidth, amountByHeight).coerceIn(6f, 26f)
            // Where the width holds the text small, the rows share most of the height left.
            val textRowDp = 4.4f * amount * LINE_HEIGHT * scale + CELL_PADDING_DP
            val rowPadDp = ((rowHeightDp - textRowDp) / 2f * 0.9f).coerceAtLeast(0f)
            return WidgetSizes(day = amount * 1.4f, amount = amount, monthLabel = monthLabel, footer = footer,
                rowPadDp = rowPadDp)
        }

        /** The size at which [text] fits into a cell: [baseSp], or less for a long amount. */
        fun fitAmountSize(text: String, baseSp: Float, cellWidthDp: Float, fontScale: Float): Float {
            if (text.isEmpty()) return baseSp
            val fits = (cellWidthDp - CELL_PADDING_DP) / textEm(text) / fontScale.coerceAtLeast(0.5f)
            return minOf(baseSp, fits).coerceAtLeast(5f)
        }

        /** Width of a day cell in dp, as last computed for this widget. */
        fun cellWidth(ctx: Context, widgetId: Int): Float =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getFloat(cellWidthKey(widgetId), 40f)

        fun monthOffset(ctx: Context, widgetId: Int): Int =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(monthOffsetKey(widgetId), 0)

        fun computeYearMonth(ctx: Context, widgetId: Int): Pair<Int, Int> {
            val cal = Calendar.getInstance().apply { add(Calendar.MONTH, monthOffset(ctx, widgetId)) }
            return cal.get(Calendar.YEAR) to (cal.get(Calendar.MONTH) + 1)
        }

        /**
         * sp text size for the day-number line in each calendar cell,
         * computed by the provider from the widget's allocated width and
         * persisted so the GridView Factory can read it cell by cell.
         */
        fun cellDaySize(ctx: Context, widgetId: Int): Float =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getFloat(daySizeKey(widgetId), 16f)

        /**
         * sp text size for the income / expense / net lines in each cell.
         * See [cellDaySize] for the storage rationale.
         */
        fun cellAmountSize(ctx: Context, widgetId: Int): Float =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getFloat(amountSizeKey(widgetId), 12f)

        // ---------- cached monthly data ----------

        /** In-memory representation of one cached month. */
        data class MonthlyCacheData(
            /** day-of-month → (income, expense). Days with zero activity are absent. */
            val perDay: Map<Int, LongArray>,
            val totalIncome: Long,
            val totalExpense: Long,
            /** false ⇒ widget shows "login required" instead of zeros. */
            val authReady: Boolean,
            /** epoch millis of the fetch; older than the last booking means fetch again. */
            val ts: Long
        )

        private fun cacheKey(widgetId: Int, year: Int, month: Int): String =
            "widget_data_${widgetId}_${year}${month.toString().padStart(2, '0')}"

        fun readCache(ctx: Context, widgetId: Int, year: Int, month: Int): MonthlyCacheData? {
            val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(cacheKey(widgetId, year, month), null) ?: return null
            return try {
                val obj = JSONObject(raw)
                val perDay = HashMap<Int, LongArray>()
                val perDayObj = obj.optJSONObject("perDay") ?: JSONObject()
                val keys = perDayObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = perDayObj.optJSONArray(k) ?: continue
                    val d = k.toIntOrNull() ?: continue
                    perDay[d] = longArrayOf(arr.optLong(0, 0L), arr.optLong(1, 0L))
                }
                // Earlier versions stored "could not fetch, not signed in" as a month of its
                // own. That is not a month; the next paint fetches it properly.
                if (!obj.optBoolean("authReady", true)) return null
                MonthlyCacheData(
                    perDay = perDay,
                    totalIncome = obj.optLong("totalIncome", 0L),
                    totalExpense = obj.optLong("totalExpense", 0L),
                    authReady = true,
                    ts = obj.optLong("ts", 0L)
                )
            } catch (e: Exception) {
                Log.w(LOG_TAG, "[cache] parse failed for widget=$widgetId $year-$month", e)
                null
            }
        }

        private fun writeCache(
            ctx: Context,
            widgetId: Int,
            year: Int,
            month: Int,
            data: MonthlyCacheData
        ) {
            val perDayObj = JSONObject()
            for ((day, pair) in data.perDay) {
                perDayObj.put(
                    day.toString(),
                    JSONArray().put(pair[0]).put(pair[1])
                )
            }
            val obj = JSONObject().apply {
                put("perDay", perDayObj)
                put("totalIncome", data.totalIncome)
                put("totalExpense", data.totalExpense)
                put("authReady", data.authReady)
                put("ts", data.ts)
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(cacheKey(widgetId, year, month), obj.toString())
                .apply()
        }

        // ---------- network fetch (background thread only) ----------

        private const val ENTRIES_ALL_PATH = "api/entries.json_array"

        /**
         * Synchronously fetches one month's worth of entries from Whooing and
         * aggregates them into per-day income/expense buckets. Caller is
         * responsible for running this off the main thread.
         */
        private fun fetchMonth(appCtx: Context, year: Int, month: Int): FetchResult {
            val wimple = WimpleImpl.getInstance() ?: return FetchResult.NotSignedIn
            val now = System.currentTimeMillis()
            // After a reboot, or once Android has ended the app, the widget runs with no
            // screen having loaded the session. It is loaded from disk here; the token and
            // the ledger are all a fetch needs. Waiting for a screen to have fetched the
            // ledgers first made the widget tell a signed-in user to sign in.
            wimple.setApplicationContext(appCtx)
            val sectionId = wimple.defaultSectionID ?: ""
            if (wimple.isAuthed != true || sectionId.isEmpty()) {
                return FetchResult.NotSignedIn
            }

            val firstOfMonth = Calendar.getInstance().apply {
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val daysInMonth = firstOfMonth.getActualMaximum(Calendar.DAY_OF_MONTH)
            // accountMap is no longer used for classification (l_account /
            // r_account in each row already carry the category). Kept only as
            // a fallback if future debugging needs to map account_id → title.

            val perDay = HashMap<Int, LongArray>()
            var totalIncome = 0L
            var totalExpense = 0L
            // Lightweight tallies surfaced in the per-fetch summary log so
            // future regressions are still easy to diagnose at a glance.
            var classifiedIncome = 0
            var classifiedExpense = 0
            var transferRows = 0
            val startDate = DateFormatUtils.getServerDateString(firstOfMonth.timeInMillis)
            val endCal = (firstOfMonth.clone() as Calendar).apply {
                set(Calendar.DAY_OF_MONTH, daysInMonth)
            }
            val endDateStr = DateFormatUtils.getServerDateString(endCal.timeInMillis)

            // Whooing returns entries in descending entry_date order with a
            // server-side cap of ~100 rows per call, regardless of the limit
            // we ask for. Two consequences:
            //
            //   (1) We can't decide pagination is "done" from row count — every
            //       batch can hit the cap with more entries waiting behind it.
            //   (2) Decrementing end_date by one day after each batch silently
            //       skips the rest of the day we just partially fetched. If
            //       day 21 has >100 entries and we only got the latest 80,
            //       moving end_date to day 20 drops the other 20+ forever
            //       (this is exactly why a busy day's income was disappearing
            //       from the widget).
            //
            // Use the doc-recommended `max` parameter instead: it returns
            // entries strictly older than the given entry_date *including
            // suffix*, so feeding it the smallest entry_date from the previous
            // batch picks up the exact cut-off point with no overlap and no
            // gap. Loop bounded for safety.
            var maxParam: String? = null
            var iteration = 0
            var grandTotalRows = 0
            try {
                while (iteration < 30) {
                    iteration++
                    val path = buildString {
                        append("?section_id=").append(sectionId)
                        append("&start_date=").append(startDate)
                        append("&end_date=").append(endDateStr)
                        append("&limit=100")
                        if (maxParam != null) append("&max=").append(maxParam)
                    }
                    val json = wimple.invokeRESTAPI(
                        RestAPIInvoker.HTTPMethod.GET,
                        ENTRIES_ALL_PATH + path,
                        ""
                    )
                    if (json == null || !json.optString("code").startsWith("2")) {
                        // No network, the quota used up, the server down: what was summed
                        // so far is part of a month at best, and is not passed off as one.
                        Log.w(LOG_TAG, "[fetch] iter=$iteration non-2xx: code=${json?.optString("code")}")
                        return FetchResult.Failed
                    }
                    val rows = json.optJSONObject("results")?.optJSONArray("rows")
                    val rowCount = rows?.length() ?: 0
                    if (rows == null || rowCount == 0) {
                        Log.d(LOG_TAG, "[fetch] iter=$iteration max=$maxParam received=0 → done")
                        break
                    }
                    grandTotalRows += rowCount

                    // Track BOTH the date-only (for the "covered start of month
                    // yet?" check) and the full entry_date string with suffix
                    // (to feed back as `max` on the next call).
                    var oldestInBatch: String? = null
                    var smallestFullEntryDate: String? = null
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        val lAccountId = row.optString("l_account_id")
                        val rAccountId = row.optString("r_account_id")
                        // x0 is Whooing's tombstone for deleted entries.
                        if (lAccountId.equals("x0", ignoreCase = true) ||
                            rAccountId.equals("x0", ignoreCase = true)) continue
                        val item = row.optString("item")
                        // Auto-generated rebalancing entries — pl.json hides
                        // them too, so we do the same.
                        if (item.startsWith("Adjusted to close")) continue
                        val amount = parseAmount(row.optString("money")) ?: continue
                        // entry_date is yyyyMMdd, optionally suffixed with
                        // ".NNNN" (per-day sequence). The full string (with
                        // suffix) is needed to drive `max=` pagination; the
                        // bare date is needed to extract day-of-month and to
                        // tell when we've covered the start of the month.
                        val fullEntryDate = parseFullEntryDate(row.opt("entry_date")) ?: continue
                        val datePart = fullEntryDate.substringBefore('.')
                        if (datePart.length < 8) continue
                        if (oldestInBatch == null || datePart < oldestInBatch) {
                            oldestInBatch = datePart
                        }
                        if (smallestFullEntryDate == null || fullEntryDate < smallestFullEntryDate) {
                            smallestFullEntryDate = fullEntryDate
                        }
                        val day = datePart.substring(6, 8).toIntOrNull() ?: continue
                        if (day < 1 || day > daysInMonth) continue

                        // entries.json_array carries the account category
                        // ("assets" / "liabilities" / "capital" / "income" /
                        // "expenses") DIRECTLY in `l_account` and `r_account`,
                        // so we just look at the first letter — robust against
                        // singular/plural variants and avoids depending on a
                        // possibly-stale local accounts cache.
                        val lFirst = row.optString("l_account").firstOrNull()
                        val rFirst = row.optString("r_account").firstOrNull()

                        val arr = perDay.getOrPut(day) { longArrayOf(0L, 0L) }
                        // Whooing's bookkeeping convention:
                        //   income recorded on the right (credit)  → 'i'
                        //   expense recorded on the left (debit)   → 'e'
                        // Reversals (refunds) flip the sides → subtract.
                        // Pure asset / liabilities / capital legs are transfers
                        // and don't count toward income or expense.
                        when {
                            rFirst == 'i' -> {
                                arr[0] += amount; totalIncome += amount; classifiedIncome++
                            }
                            lFirst == 'i' -> {
                                arr[0] -= amount; totalIncome -= amount; classifiedIncome++
                            }
                            lFirst == 'e' -> {
                                arr[1] += amount; totalExpense += amount; classifiedExpense++
                            }
                            rFirst == 'e' -> {
                                arr[1] -= amount; totalExpense -= amount; classifiedExpense++
                            }
                            else -> transferRows++
                        }
                    }

                    Log.d(LOG_TAG, "[fetch] iter=$iteration max=$maxParam received=$rowCount oldest=$oldestInBatch smallestFull=$smallestFullEntryDate")

                    // Stop when we have nothing usable to paginate from, or
                    // when the smallest entry_date in the batch has reached
                    // the start of the month — the server has nothing older
                    // to give us within the requested date window.
                    if (smallestFullEntryDate == null) break
                    if (oldestInBatch != null && oldestInBatch < startDate) break

                    val nextMax = smallestFullEntryDate
                    if (maxParam != null && nextMax >= maxParam) {
                        // Defensive: the server returned a row whose full
                        // entry_date is at or beyond the previous max, so
                        // we'd just spin re-fetching the same batch. Bail.
                        Log.w(LOG_TAG, "[fetch] iter=$iteration nextMax=$nextMax not before max=$maxParam → stop")
                        break
                    }
                    maxParam = nextMax
                }
                Log.d(LOG_TAG, "[fetch] done iterations=$iteration rows=$grandTotalRows days=${perDay.size} income=$totalIncome expense=$totalExpense (i=$classifiedIncome e=$classifiedExpense xfer=$transferRows)")
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "[fetch] failed", t)
                return FetchResult.Failed
            }

            return FetchResult.Month(MonthlyCacheData(
                perDay = perDay,
                totalIncome = totalIncome,
                totalExpense = totalExpense,
                authReady = true,
                ts = now
            ))
        }

        private fun parseAmount(s: String): Long? {
            if (s.isEmpty()) return null
            return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong()
        }

        /**
         * Renders a Whooing entry_date back to its canonical "YYYYMMDD" or
         * "YYYYMMDD.NNNN" string. The JSON shape varies — sometimes a
         * quoted string, sometimes a JSON number that the parser stores as
         * Long (no suffix) or Double (with suffix). For Doubles we have to
         * reconstruct the suffix by hand because Double.toString switches
         * to scientific notation above 10⁷, which would mangle the date.
         */
        private fun parseFullEntryDate(raw: Any?): String? = when (raw) {
            null -> null
            is String -> raw
            is Long -> raw.toString()
            is Double -> {
                val intPart = raw.toLong()
                val fracPart = Math.round((raw - intPart) * 10000.0).toInt()
                if (fracPart > 0) {
                    java.lang.String.format(java.util.Locale.US, "%d.%04d", intPart, fracPart)
                } else {
                    intPart.toString()
                }
            }
            is Number -> raw.toLong().toString()
            else -> raw.toString()
        }

        // ---------- formatting helpers (also used by Factory) ----------

        /**
         * Compact KRW-style number formatting that fits inside ~50dp wide cells.
         * Bands chosen to keep widgets readable while staying recognizable to
         * Korean users (만 = 10⁴, 억 = 10⁸). Sub-만 amounts are shown as
         * "0.x만" so the unit is consistent across the calendar.
         */
        fun formatCompact(amount: Long): String {
            val sign = if (amount < 0) "-" else ""
            val abs = abs(amount)
            return when {
                abs == 0L -> "0"
                abs < 10_000L ->
                    "$sign${java.lang.String.format(java.util.Locale.US, "%.1f", abs / 10_000.0)}만"
                abs < 100_000_000L -> "$sign${abs / 10_000}만"
                else -> "$sign${abs / 100_000_000}억"
            }
        }

        /**
         * [formatCompact] with exactly one sign: "+" for a gain, "-" for a loss. Putting a
         * fixed "+" or "-" in front of formatCompact gave "+-5만" for a reversed income and
         * "--5만" for a day whose refunds exceeded its spending.
         */
        fun signedCompact(amount: Long): String =
            if (amount > 0) "+${formatCompact(amount)}" else formatCompact(amount)

        /**
         * Income amount → green shade. Four bands (≤10만 / ≤30만 / ≤100만 / >100만)
         * map to progressively darker Material green (400 / 600 / 800 / 900) so
         * magnitude reads at a glance from across the home screen.
         */
        fun incomeColorFor(amount: Long): Int {
            val a = abs(amount)
            return when {
                a <= 100_000L -> 0xFF66BB6A.toInt()       // green 400
                a <= 300_000L -> 0xFF43A047.toInt()       // green 600
                a <= 1_000_000L -> 0xFF2E7D32.toInt()     // green 800
                else -> 0xFF1B5E20.toInt()                // green 900
            }
        }

        /**
         * Expense counterpart to [incomeColorFor]; same four bands mapped to
         * Material red 400 / 600 / 800 / 900.
         */
        fun expenseColorFor(amount: Long): Int {
            val a = abs(amount)
            return when {
                a <= 100_000L -> 0xFFEF5350.toInt()       // red 400
                a <= 300_000L -> 0xFFE53935.toInt()       // red 600
                a <= 1_000_000L -> 0xFFC62828.toInt()     // red 800
                else -> 0xFFB71C1C.toInt()                // red 900
            }
        }
    }
}
