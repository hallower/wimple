package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import kr.blogspot.charlie0301.wimple.model.Account
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier
import kr.blogspot.charlie0301.wimple.impl.ConfirmBookings
import kr.blogspot.charlie0301.wimple.impl.LearningDataCleanup
import kr.blogspot.charlie0301.wimple.impl.LocalReviewGates
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.ShadowMode
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Item
import java.util.Calendar

/**
 * Phase 2 review queue screen, extended in Phase 4 to drive the AI cascade. On entry every
 * row that doesn't already carry a cached [BankNotificationClassifier.Result] gets queued
 * for classification — sequential, foreground-only because ML Kit Prompt API rejects
 * background calls. Each completion persists back into [LocalReviewQueue.setClassification]
 * so re-entering the screen never repeats inference for the same row.
 *
 * Confirm flow ([확정] one-tap, [선택] picker) is Phase 5; for now only [Dismiss] and
 * [Manual entry] are wired.
 */
class BankNotificationReviewActivity : AppCompatActivity() {

    private lateinit var adapter: ReviewAdapter
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var toolbar: Toolbar
    private lateinit var dualUseBanner: TextView
    private lateinit var classificationNotice: TextView
    /** Holds every classification pass while on-device AI availability is still unknown. */
    private val availabilityGate = LocalReviewGates.AvailabilityGate { onComplete ->
        GenAiAvailability.refresh(this) { onComplete() }
    }

    /**
     * Tracks the currently-running classify job so a second resume (or finish()) cancels in-
     * flight inference instead of leaking a coroutine into the next screen. Single job is
     * fine because we classify rows serially.
     */
    private var classifyJob: Job? = null

    private lateinit var confirmController: BankNotificationConfirmController

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLock.guard(this, savedInstanceState) { super.onCreate(it) }) return
        // Restored on its own after the process died (Recents): the session that holds the
        // accounts, entries and monthly items is gone, so classifying or booking here would
        // run against nothing. Go through the normal start instead.
        if (WimpleImpl.getInstance()?.isInitializedFinished() != true) {
            startActivity(Intent(this, SplashScreenActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_bank_notification_review)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = getString(R.string.bank_noti_review_title)
        }

        listView = findViewById(R.id.review_list)
        emptyView = findViewById(R.id.empty_view)
        dualUseBanner = findViewById(R.id.dual_use_banner)
        classificationNotice = findViewById(R.id.classification_notice)
        adapter = ReviewAdapter()
        listView.adapter = adapter

        confirmController = BankNotificationConfirmController(this) { refresh() }

        // Drop learned rows keyed on bank/account names once; waits until accounts are cached
        // so account-title matches are part of the check.
        // Also waits until on-device AI availability is known: the cleanup is engine-dependent
        // (issue #26) and marks itself done, so running it as AI on a phone without AI would
        // skip the rule engine's owner-name cleanup for good.
        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        if (accounts.isNotEmpty() &&
            GenAiAvailability.check(this) != GenAiAvailability.Status.UNKNOWN) {
            lifecycleScope.launch(Dispatchers.IO) {
                LearningDataCleanup.runIfNeeded(applicationContext, accounts)
            }
        }
        // Fill the 3-month entry cache (similarity candidates) if it is due; throttled.
        WimpleImpl.getInstance()?.syncEntryCacheIfNeeded()

        dualUseBanner.setOnClickListener {
            // Settings is a fragment hosted by WimpleActivity, not its own activity. Send
            // the user there via the same EXTRA_OPEN_MENU plumbing used for manual entry.
            val intent = Intent(this, WimpleActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_preference)
            startActivity(intent)
        }

        listView.setOnItemLongClickListener { _, _, position, _ ->
            val item = adapter.getItem(position) as? LocalReviewQueue.ReviewItem
                ?: return@setOnItemLongClickListener true
            // A row being booked keeps its place until the answer arrives.
            if (ConfirmBookings.stateOf(item) == ConfirmBookings.State.IN_FLIGHT) {
                Toast.makeText(this, R.string.bank_noti_review_confirm_busy, Toast.LENGTH_SHORT).show()
                return@setOnItemLongClickListener true
            }
            AlertDialog.Builder(this)
                .setMessage(R.string.bank_noti_review_delete_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    ShadowMode.onIgnored(this, item.id, ShadowMode.VIA_DELETE)
                    LocalReviewQueue.removeById(this, item.id)
                    refresh()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }

    override fun onResume() {
        super.onResume()
        confirmController.attach()
        refreshDualUseBanner()
        refresh()
        // The queue made room by dropping its oldest rows while nobody was looking: say so
        // once, so a missing old notification is not a mystery.
        val dropped = LocalReviewQueue.takeDroppedCount(this)
        if (dropped > 0) {
            Toast.makeText(this, getString(R.string.bank_noti_review_queue_trimmed, dropped), Toast.LENGTH_LONG).show()
        }
        // A phone that can run the model but has not fetched it yet: ask for the download
        // now. Rows are classified from confirmed entries until it is there.
        GenAiAvailability.ensureModel(applicationContext)
        startClassificationPass()
        // Rows added or removed while the screen is in front (a notification arriving, a
        // booking finishing) show up at once, and new rows get classified without leaving.
        getSharedPreferences(LocalReviewQueue.PREFS_FILE, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(queueListener)
        // Never stack the log-send prompt on top of the first-time tutorial.
        if (!maybeShowTutorial()) ClassificationLogSender.maybePrompt(this)
    }

    private val queueListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@OnSharedPreferenceChangeListener
        refresh()
        // Don't restart (and so cancel) a pass that is running; it reads the queue as it goes.
        if (classifyJob?.isActive != true && adapter.itemsSnapshot().any { it.classificationJson == null }) {
            startClassificationPass()
        }
    }

    /** Returns true when the tutorial was shown. */
    private fun maybeShowTutorial(): Boolean {
        if (!intent.getBooleanExtra(EXTRA_SHOW_TUTORIAL, false)) return false
        // Consume the extra so rotation / back-stack re-entry doesn't re-trigger.
        intent.removeExtra(EXTRA_SHOW_TUTORIAL)
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (prefs.getBoolean(KEY_AI_REVIEW_TUTORIAL_SHOWN, false)) return false
        prefs.edit().putBoolean(KEY_AI_REVIEW_TUTORIAL_SHOWN, true).apply()
        showTutorialDialog()
        return true
    }

    private fun showTutorialDialog() {
        data class TutorialPage(val icon: String, val title: String, val desc: String)

        val pages = listOf(
            TutorialPage(
                getString(R.string.tutorial_page1_icon),
                getString(R.string.tutorial_page1_title),
                getString(R.string.tutorial_page1_desc)
            ),
            TutorialPage(
                getString(R.string.tutorial_page2_icon),
                getString(R.string.tutorial_page2_title),
                getString(R.string.tutorial_page2_desc)
            ),
            TutorialPage(
                getString(R.string.tutorial_page3_icon),
                getString(R.string.tutorial_page3_title),
                getString(R.string.tutorial_page3_desc)
            ),
            TutorialPage(
                getString(R.string.tutorial_page4_icon),
                getString(R.string.tutorial_page4_title),
                getString(R.string.tutorial_page4_desc)
            ),
            TutorialPage(
                getString(R.string.tutorial_page5_icon),
                getString(R.string.tutorial_page5_title),
                getString(R.string.tutorial_page5_desc)
            )
        )

        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_ai_tutorial, null)
        val pager = dialogView.findViewById<androidx.viewpager2.widget.ViewPager2>(R.id.tutorial_pager)
        val indicatorLayout = dialogView.findViewById<android.widget.LinearLayout>(R.id.page_indicator_layout)
        val btnPrev = dialogView.findViewById<Button>(R.id.btn_tutorial_prev)
        val btnNext = dialogView.findViewById<Button>(R.id.btn_tutorial_next)

        // Build dot indicators
        val density = resources.displayMetrics.density
        val dotSize = (8 * density).toInt()
        val dotMargin = (4 * density).toInt()
        val dots = pages.indices.map { i ->
            android.view.View(this).also { dot ->
                val params = android.widget.LinearLayout.LayoutParams(dotSize, dotSize)
                params.setMargins(dotMargin, 0, dotMargin, 0)
                dot.layoutParams = params
                dot.background = android.graphics.drawable.GradientDrawable().also { d ->
                    d.shape = android.graphics.drawable.GradientDrawable.OVAL
                    d.setColor(
                        if (i == 0) getColor(R.color.md_theme_primary)
                        else getColor(R.color.md_theme_outline_variant)
                    )
                }
                indicatorLayout.addView(dot)
            }
        }

        fun updateDots(current: Int) {
            dots.forEachIndexed { i, dot ->
                (dot.background as? android.graphics.drawable.GradientDrawable)?.setColor(
                    if (i == current) getColor(R.color.md_theme_primary)
                    else getColor(R.color.md_theme_outline_variant)
                )
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tutorial_title)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        pager.registerOnPageChangeCallback(object : androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateDots(position)
                btnPrev.visibility = if (position > 0) View.VISIBLE else View.INVISIBLE
                btnNext.text = getString(
                    if (position == pages.lastIndex) R.string.tutorial_btn_start else R.string.tutorial_btn_next
                )
            }
        })

        btnPrev.setOnClickListener { pager.currentItem = pager.currentItem - 1 }
        btnNext.setOnClickListener {
            if (pager.currentItem < pages.lastIndex) {
                pager.currentItem = pager.currentItem + 1
            } else {
                dialog.dismiss()
            }
        }

        // Show the dialog first so ViewPager2's internal RecyclerView is fully measured
        // before the adapter creates its first ViewHolder. Setting the adapter before show()
        // causes onCreateViewHolder to run while the RecyclerView still has 0 dimensions,
        // making all items 0px wide — they all appear stacked on the first "page" until
        // the user swipes and forces a re-layout.
        dialog.show()

        pager.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun getItemCount() = pages.size
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.item_ai_tutorial_page, parent, false)
                v.layoutParams = android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
                return object : androidx.recyclerview.widget.RecyclerView.ViewHolder(v) {}
            }
            override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
                val page = pages[position]
                holder.itemView.findViewById<TextView>(R.id.tutorial_icon).text = page.icon
                holder.itemView.findViewById<TextView>(R.id.tutorial_title).text = page.title
                holder.itemView.findViewById<TextView>(R.id.tutorial_desc).text = page.desc
            }
        }
    }

    /**
     * Show the dual-use warning whenever the user has both outside-input forwarding
     * (KEY_BANK_NOTI_FORWARD) and local review (KEY_BANK_NOTI_LOCAL_REVIEW) on. Re-evaluated
     * every onResume so toggling either setting reflects on next entry.
     */
    private fun refreshDualUseBanner() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val outsideOn = prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_FORWARD, false)
        val localOn = prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, false)
        dualUseBanner.visibility = if (outsideOn && localOn) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        super.onPause()
        // Cancel in-flight classification when leaving the screen — the model's checkStatus
        // path is foreground-only and we don't want a half-finished call to update the queue
        // after the user has moved on. The coroutine itself ends once it sees the cancel.
        classifyJob?.cancel()
        classifyJob = null
        getSharedPreferences(LocalReviewQueue.PREFS_FILE, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(queueListener)
        // Stop sequencing the batch; a request already sent completes in ConfirmBookings.
        if (::confirmController.isInitialized) confirmController.release()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.bank_noti_review, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish(); true
            }
            R.id.menu_clear_all -> {
                confirmClearAll(); true
            }
            R.id.menu_confirm_all_ready -> {
                confirmAllReady(); true
            }
            R.id.menu_show_transfers -> {
                showTransferHistoryDialog(); true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun confirmAllReady() {
        val readyItems = adapter.itemsSnapshot().mapNotNull { item ->
            val r = BankNotificationClassifier.Result.fromJson(item.classificationJson)
            if (r?.state == BankNotificationClassifier.State.READY && isBookable(item, r)) item to r else null
        }
        if (readyItems.isEmpty()) return
        confirmController.confirmBatch(readyItems.filter { it.first.bookingAt == null })
    }

    private fun confirmRow(item: LocalReviewQueue.ReviewItem, result: BankNotificationClassifier.Result) {
        confirmController.confirmOne(item, result)
    }

    /**
     * User-triggered retry on an UNPARSED / ERROR row. Drop the cached result so the row
     * goes back to "pending", refresh the list (badge flips to "확인 중…"), then kick the
     * classification pass — which now picks the row up again because its classificationJson
     * is null. Cancels any in-flight pass first so the resumed pass doesn't double-classify.
     */
    private fun retryClassification(item: LocalReviewQueue.ReviewItem) {
        classifyJob?.cancel()
        classifyJob = null
        LocalReviewQueue.resetClassification(this, item.id)
        refresh()
        startClassificationPass()
    }

    private fun confirmClearAll() {
        if (LocalReviewQueue.count(this) == 0) return
        AlertDialog.Builder(this)
            .setMessage(R.string.bank_noti_review_clear_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                LocalReviewQueue.clear(this)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ── Task 1: 수동 월별거래 연계 ──────────────────────────────────────────────

    /**
     * 월별 거래 목록을 다이얼로그로 표시하고 사용자가 선택한 항목의 계좌 정보를
     * 해당 알림 행에 적용한다. 금액은 기존 분류 결과 또는 본문 추출 값을 우선 사용한다.
     * 선택 후 행은 READY(금액 있음) 또는 AMBIGUOUS(금액 없음) 상태로 갱신된다.
     * 이체의 한쪽 알림에 이체 성격의 월별 거래를 고르면 두 알림을 합쳐 한 건으로 등록한다.
     */
    private fun showMonthlyLinkPicker(item: LocalReviewQueue.ReviewItem) = pickMonthlyItem { mi ->
        val partner = findTransferPartner(item)
        if (partner != null && monthlyKindFromTypes(mi.leftAccount, mi.rightAccount) == "transfer") {
            val (inflowItem, outflowItem) = transferLegs(item, partner)
            confirmMergedAsMonthly(inflowItem, outflowItem, mi)
        } else {
            applyMonthlyLink(item, mi)
        }
    }

    private fun pickMonthlyItem(onPicked: (Item) -> Unit) {
        // Today's due-day is first, then forward through the rest of the month, wrapping
        // day 31 to day 1, ending at yesterday — e.g. today=25: 25, 26, …, 31, 1, 2, …, 24.
        val today = monthlyDayOfMonth(System.currentTimeMillis())
        val monthlies = WimpleImpl.getInstance()?.monthlyItemDBHandler?.allItems.orEmpty()
            .sortedBy { mi -> DateFormatUtils.dayForwardOffset(today, monthlyDayOfMonth(mi.date ?: 0L)) }
        if (monthlies.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.bank_noti_review_monthly_link_dialog_title)
                .setMessage(R.string.bank_noti_review_monthly_link_empty)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()

        val listView = android.widget.ListView(this)
        listView.adapter = object : android.widget.ArrayAdapter<Any>(this, 0, monthlies) {
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val mi = monthlies[position]
                val v = convertView ?: LayoutInflater.from(context)
                    .inflate(R.layout.item_monthly_link_picker, parent, false)
                val lTitle = accounts.firstOrNull { it.id == mi.leftAccountID }?.title ?: mi.leftAccountID
                val rTitle = accounts.firstOrNull { it.id == mi.rightAccountID }?.title ?: mi.rightAccountID
                val dueDay = monthlyDayOfMonth(mi.date ?: 0L)
                val amt = mi.amount?.toLong() ?: 0L
                v.findViewById<android.widget.TextView>(R.id.monthly_item_name).text = mi.item
                v.findViewById<android.widget.TextView>(R.id.monthly_item_amount).text =
                    if (amt > 0L) "%,d원".format(amt) else ""
                v.findViewById<android.widget.TextView>(R.id.monthly_item_left).text = lTitle
                v.findViewById<android.widget.TextView>(R.id.monthly_item_right).text = rTitle
                v.findViewById<android.widget.TextView>(R.id.monthly_item_day).text =
                    getString(R.string.bank_noti_review_monthly_day_format, dueDay)
                return v
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.bank_noti_review_monthly_link_dialog_title)
            .setView(listView)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        listView.setOnItemClickListener { _, _, which, _ ->
            dialog.dismiss()
            onPicked(monthlies[which])
        }
        dialog.show()
    }

    private fun applyMonthlyLink(item: LocalReviewQueue.ReviewItem, mi: Item) {
        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        val lAcc = accounts.firstOrNull { it.id == mi.leftAccountID }
        val rAcc = accounts.firstOrNull { it.id == mi.rightAccountID }
        if (lAcc == null || rAcc == null) {
            Toast.makeText(this, R.string.bank_noti_review_confirm_skip_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        // 금액: 기존 분류 결과 → 본문 추출 순으로 시도
        val existingAmt = BankNotificationClassifier.Result.fromJson(item.classificationJson)?.amount
        val amount = existingAmt?.takeIf { it > 0.0 }
            ?: BankNotificationClassifier.extractAmountFromText("${item.title}\n${item.text}")

        val kind = monthlyKindFromTypes(mi.leftAccount, mi.rightAccount)
        val state = if (amount != null && amount > 0.0) BankNotificationClassifier.State.READY
                    else BankNotificationClassifier.State.AMBIGUOUS

        val result = BankNotificationClassifier.Result(
            state = state,
            kind = kind,
            merchant = mi.item.ifBlank { null },
            amount = amount,
            leftAccountId = lAcc.id,
            leftAccountTitle = lAcc.title,
            rightAccountId = rAcc.id,
            rightAccountTitle = rAcc.title,
            source = BankNotificationClassifier.Source.MONTHLY,
            confidence = 1.0,
            reason = REASON_USER_MONTHLY_LINK
        )
        LocalReviewQueue.setClassification(this, item.id, result.toJson())
        if (amount == null || amount <= 0.0) {
            Toast.makeText(this, R.string.bank_noti_review_monthly_link_no_amount, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, R.string.bank_noti_review_monthly_link_applied, Toast.LENGTH_SHORT).show()
        }
        refresh()
    }

    /** Item의 좌·우 계정 타입으로 kind 결정 (분류기와 동일 로직) */
    private fun monthlyKindFromTypes(leftType: String?, rightType: String?): String {
        val l = leftType.orEmpty(); val r = rightType.orEmpty()
        return when {
            l == "income" || r == "income" -> "income"
            l == "expenses" || r == "expenses" -> "expense"
            else -> "transfer"
        }
    }

    private fun monthlyDayOfMonth(epochMs: Long): Int =
        Calendar.getInstance().apply { timeInMillis = epochMs }.get(Calendar.DAY_OF_MONTH)

    // ── Task 3b: 기존 이체 내역 보기 ────────────────────────────────────────────

    /**
     * 캐시된 거래 중 좌·우 계정이 모두 자산/부채 타입인 항목(= 계좌이체)을 다이얼로그로
     * 표시한다. 사용자가 이체 패턴을 파악해 수동 분류 시 참고용으로 활용한다.
     */
    private fun showTransferHistoryDialog() {
        val entries = WimpleImpl.getInstance()?.cachedEntries.orEmpty()
        val transfers = entries.filter { e ->
            val l = e.leftAccount.orEmpty()
            val r = e.rightAccount.orEmpty()
            (l == "assets" || l == "liabilities") && (r == "assets" || r == "liabilities")
        }.sortedByDescending { it.date }

        if (transfers.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.bank_noti_review_transfer_history_title)
                .setMessage(R.string.bank_noti_review_transfer_history_empty)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        val labels = transfers.take(50).map { e ->
            val lTitle = accounts.firstOrNull { it.id == e.leftAccountID }?.title ?: e.leftAccountID
            val rTitle = accounts.firstOrNull { it.id == e.rightAccountID }?.title ?: e.rightAccountID
            getString(
                R.string.bank_noti_review_transfer_history_item_format,
                e.item.orEmpty(), e.amount?.toLong() ?: 0L, lTitle, rTitle
            )
        }.toTypedArray()

        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        AlertDialog.Builder(this)
            .setTitle("${getString(R.string.bank_noti_review_transfer_history_title)} (${transfers.size}건)")
            .setAdapter(adapter, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Hand off to manual entry. Attaches everything the cached classifier output knows so
     * the form arrives prefilled (title/amount) and pre-selected (left/right accounts) when
     * those are available, and tagged with the review session ids so the form's success
     * branch can remove the queue row plus learn the user's confirmed account pair into
     * [MerchantMappingDBHandler].
     *
     * UNPARSED rows or those missing fields fall back gracefully: only the keys we know go
     * onto the intent, and the form ignores any subset that's not present.
     */
    /**
     * Task 4: re-derive a suggestion from the notification text alone (skipping the monthly-
     * item match) and hand off to [openManualEntry] with it, instead of the cached MONTHLY
     * result. Runs a fresh on-device LLM pass, so it's only triggered on demand — not for
     * every row — when the user explicitly overrides a monthly auto-match.
     */
    private fun reclassifyForManualEntry(item: LocalReviewQueue.ReviewItem, onDone: () -> Unit) {
        Toast.makeText(this, R.string.bank_noti_review_reclassifying, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val textBased = try {
                BankNotificationClassifier.classifyForManualEntry(this@BankNotificationReviewActivity, item)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                null
            }
            onDone()
            // The user is leaving the monthly match behind: with no text-based result, open
            // the form with the notification alone rather than the match's accounts.
            openManualEntry(item, overrideResult = textBased, useCached = false)
        }
    }

    private fun openManualEntry(
        item: LocalReviewQueue.ReviewItem,
        overrideResult: BankNotificationClassifier.Result? = null,
        partnerItemId: String? = null,
        useCached: Boolean = true
    ) {
        val intent = Intent(this, WimpleActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(WimpleActivity.EXTRA_OPEN_MENU, R.id.menu_transaction_insert)

        if (partnerItemId != null) {
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_PARTNER_ITEM_ID, partnerItemId)
        }

        val result = overrideResult
            ?: if (useCached) BankNotificationClassifier.Result.fromJson(item.classificationJson) else null
        // The form is dated when the notification arrived (see ConfirmBookings).
        intent.putExtra(WimpleActivity.EXTRA_PREFILL_DATE, item.time)
        if (result != null) {
            result.merchant?.takeIf { it.isNotBlank() }?.let {
                intent.putExtra(WimpleActivity.EXTRA_PREFILL_TITLE, it)
            }
            result.leftAccountId?.takeIf { it.isNotBlank() }?.let {
                intent.putExtra(WimpleActivity.EXTRA_PREFILL_LEFT_ACCOUNT_ID, it)
            }
            result.rightAccountId?.takeIf { it.isNotBlank() }?.let {
                intent.putExtra(WimpleActivity.EXTRA_PREFILL_RIGHT_ACCOUNT_ID, it)
            }
            // Tag the launch as a review session so the form's success branch can close the
            // loop. Only attach when we have enough to learn from — merchant + kind drive
            // the mapping key; without those there's nothing to upsert (we still attach the
            // item id so the row gets removed on success).
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_ITEM_ID, item.id)
            // A cancellation's accounts are reversed — without merchant/kind the form books it
            // but learns nothing from it.
            if (!result.refund) {
                result.merchant?.takeIf { it.isNotBlank() }?.let {
                    intent.putExtra(WimpleActivity.EXTRA_REVIEW_MERCHANT, it)
                }
                result.kind?.takeIf { it.isNotBlank() }?.let {
                    intent.putExtra(WimpleActivity.EXTRA_REVIEW_KIND, it)
                }
            }
        } else {
            // Even with no classification (UNPARSED, ERROR, or pre-classify dismiss), still
            // tag the item id so a manual submit removes the row.
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_ITEM_ID, item.id)
        }

        // Amount handled separately so the regex fallback covers BOTH the no-Result case
        // (UNPARSED with no classification yet, or ERROR) AND the Result-without-amount
        // case (extract returned a kind/merchant but no amount). Without this fallback the
        // user lands on a blank amount field while the original notification text — visible
        // in the panel above — already contains the digits they need to retype.
        val prefillAmount = result?.amount?.takeIf { it > 0.0 }
            ?: BankNotificationClassifier.extractAmountFromText("${item.title}\n${item.text}")
        if (prefillAmount != null) {
            intent.putExtra(WimpleActivity.EXTRA_PREFILL_AMOUNT, prefillAmount)
        }

        // Original body attached so the form can host a non-interactive reference panel
        // above the inputs. Lets the user check what the bank notification actually said
        // while fixing a misclassified title / picking accounts, rather than having to
        // remember from the review screen.
        if (item.text.isNotBlank()) {
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TEXT, item.text)
        }
        if (item.title.isNotBlank()) {
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TITLE, item.title)
        }
        val sourceLabel = item.appLabel ?: item.packageName
        if (sourceLabel.isNotBlank()) {
            intent.putExtra(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_SOURCE, sourceLabel)
        }

        startActivity(intent)
    }

    /** The two legs of a transfer as (receiving, sending). */
    private fun transferLegs(
        item: LocalReviewQueue.ReviewItem,
        partner: LocalReviewQueue.ReviewItem
    ): Pair<LocalReviewQueue.ReviewItem, LocalReviewQueue.ReviewItem> {
        val itemText = "${item.title} ${item.text}"
        val partnerText = "${partner.title} ${partner.text}"
        // Same direction reading as the classifier's pairing (markers and movement verbs).
        val itemInflow = BankNotificationClassifier.isInflowOrReceived(itemText)
        val partnerInflow = BankNotificationClassifier.isInflowOrReceived(partnerText)
        return if (itemInflow && !partnerInflow) {
            item to partner
        } else if (partnerInflow && !itemInflow) {
            partner to item
        } else {
            if (BankNotificationClassifier.isOutflowOrSent(itemText)) partner to item else item to partner
        }
    }

    private fun mergedAmount(inflowItem: LocalReviewQueue.ReviewItem, outflowItem: LocalReviewQueue.ReviewItem): Double =
        BankNotificationClassifier.extractAmountFromText("${inflowItem.title}\n${inflowItem.text}")
            ?: BankNotificationClassifier.extractAmountFromText("${outflowItem.title}\n${outflowItem.text}")
            ?: 0.0

    /**
     * The monthly item to offer for a merged transfer: the one a leg was already linked to
     * (before its partner arrived), else the one that looks like this transfer.
     */
    private fun suggestedMonthlyFor(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        inflowAcc: Account?,
        outflowAcc: Account?,
        amount: Double
    ): Item? {
        val monthlies = WimpleImpl.getInstance()?.monthlyItemDBHandler?.allItems.orEmpty()
        val linked = listOf(inflowItem, outflowItem).firstNotNullOfOrNull { leg ->
            BankNotificationClassifier.Result.fromJson(leg.classificationJson)
                ?.takeIf { it.reason == REASON_USER_MONTHLY_LINK && it.kind == "transfer" }
        }
        return linked?.let { r ->
            monthlies.firstOrNull {
                it.item == r.merchant && it.leftAccountID == r.leftAccountId && it.rightAccountID == r.rightAccountId
            }
        } ?: BankNotificationClassifier.findMonthlyTransfer(
            monthlies, inflowItem.time, amount, inflowAcc?.id, outflowAcc?.id
        )
    }

    /** The monthly choices of the merge dialogs; [onChosen] closes the dialog they are in. */
    private fun mergeMonthlyView(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        suggested: Item?,
        onChosen: () -> Unit
    ): View {
        val view = LayoutInflater.from(this).inflate(R.layout.view_merge_monthly, null)
        if (suggested != null) {
            view.findViewById<Button>(R.id.btn_merge_monthly_suggested).apply {
                text = getString(R.string.bank_noti_review_merge_transfer_monthly_suggested, suggested.item)
                visibility = View.VISIBLE
                setOnClickListener {
                    onChosen()
                    confirmMergedAsMonthly(inflowItem, outflowItem, suggested)
                }
            }
        }
        view.findViewById<Button>(R.id.btn_merge_monthly_pick).setOnClickListener {
            onChosen()
            pickMonthlyItem { mi -> confirmMergedAsMonthly(inflowItem, outflowItem, mi) }
        }
        return view
    }

    /** Shows what will be booked, then books both legs once, as [mi] with its accounts. */
    private fun confirmMergedAsMonthly(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        mi: Item
    ) {
        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        val lAcc = accounts.firstOrNull { it.id == mi.leftAccountID }
        val rAcc = accounts.firstOrNull { it.id == mi.rightAccountID }
        val amount = mergedAmount(inflowItem, outflowItem)
        if (lAcc == null || rAcc == null || amount <= 0.0) {
            Toast.makeText(this, R.string.bank_noti_review_confirm_skip_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        val name = mi.item?.takeIf { it.isNotBlank() } ?: BankNotificationClassifier.TRANSFER_MERCHANT
        AlertDialog.Builder(this)
            .setTitle(R.string.bank_noti_review_merge_transfer_dialog_title)
            .setMessage(
                getString(
                    R.string.bank_noti_review_merge_transfer_monthly_msg,
                    name, lAcc.title, rAcc.title,
                    getString(R.string.bank_noti_review_amount_format, amount.toLong())
                )
            )
            .setPositiveButton(R.string.bank_noti_review_confirm) { _, _ ->
                confirmController.confirmMerged(inflowItem, outflowItem, lAcc, rAcc, amount, monthlyName = name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleMergeTransfer(item: LocalReviewQueue.ReviewItem, partner: LocalReviewQueue.ReviewItem) {
        val (inflowItem, outflowItem) = transferLegs(item, partner)
        val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        val assetAccounts = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        val inflowAcc = BankNotificationClassifier.resolveAccount(inflowItem, accounts)
        val outflowAcc = BankNotificationClassifier.resolveAccount(outflowItem, accounts)

        val amount = mergedAmount(inflowItem, outflowItem)

        if (inflowAcc != null && outflowAcc != null) {
            var dialog: AlertDialog? = null
            val suggested = suggestedMonthlyFor(inflowItem, outflowItem, inflowAcc, outflowAcc, amount)
            dialog = AlertDialog.Builder(this)
                .setView(mergeMonthlyView(inflowItem, outflowItem, suggested) { dialog?.dismiss() })
                .setTitle(R.string.bank_noti_review_merge_transfer_dialog_title)
                .setMessage(
                    getString(
                        R.string.bank_noti_review_merge_transfer_confirm_msg,
                        inflowAcc.title,
                        outflowAcc.title,
                        String.format("%,d원", amount.toLong())
                    )
                )
                .setPositiveButton(R.string.bank_noti_review_merge_transfer_action_confirm) { _, _ ->
                    confirmController.confirmMerged(inflowItem, outflowItem, inflowAcc, outflowAcc, amount)
                }
                .setNeutralButton(R.string.bank_noti_review_merge_transfer_action_manual) { _, _ ->
                    openManualEntryForMerge(inflowItem, outflowItem, inflowAcc, outflowAcc, amount)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            showAccountSelectionForMerge(inflowItem, outflowItem, assetAccounts, inflowAcc, outflowAcc, amount)
        }
    }

    private fun showAccountSelectionForMerge(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        assetAccounts: List<Account>,
        preselectedInflow: Account?,
        preselectedOutflow: Account?,
        amount: Double
    ) {
        if (assetAccounts.isEmpty()) {
            openManualEntryForMerge(inflowItem, outflowItem, preselectedInflow, preselectedOutflow, amount)
            return
        }

        val accountTitles = assetAccounts.map { it.title }.toTypedArray()
        val pad = (16 * resources.displayMetrics.density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val tvInflow = TextView(this).apply {
            text = getString(R.string.bank_noti_review_merge_transfer_inflow_label)
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt())
        }
        val spinnerInflow = Spinner(this).apply {
            adapter = ArrayAdapter(this@BankNotificationReviewActivity, android.R.layout.simple_spinner_dropdown_item, accountTitles)
            preselectedInflow?.let { acc ->
                val idx = assetAccounts.indexOfFirst { it.id == acc.id }
                if (idx >= 0) setSelection(idx)
            }
        }

        val tvOutflow = TextView(this).apply {
            text = getString(R.string.bank_noti_review_merge_transfer_outflow_label)
            setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt())
        }
        val spinnerOutflow = Spinner(this).apply {
            adapter = ArrayAdapter(this@BankNotificationReviewActivity, android.R.layout.simple_spinner_dropdown_item, accountTitles)
            preselectedOutflow?.let { acc ->
                val idx = assetAccounts.indexOfFirst { it.id == acc.id }
                if (idx >= 0) setSelection(idx)
            }
        }

        layout.addView(tvInflow)
        layout.addView(spinnerInflow)
        layout.addView(tvOutflow)
        layout.addView(spinnerOutflow)
        var dialog: AlertDialog? = null
        val suggested = suggestedMonthlyFor(inflowItem, outflowItem, preselectedInflow, preselectedOutflow, amount)
        layout.addView(mergeMonthlyView(inflowItem, outflowItem, suggested) { dialog?.dismiss() })

        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.bank_noti_review_merge_transfer_dialog_title)
            .setView(layout)
            .setPositiveButton(R.string.bank_noti_review_merge_transfer_action_confirm) { _, _ ->
                val selectedInflow = assetAccounts.getOrNull(spinnerInflow.selectedItemPosition)
                val selectedOutflow = assetAccounts.getOrNull(spinnerOutflow.selectedItemPosition)
                if (selectedInflow != null && selectedOutflow != null) {
                    if (selectedInflow.id == selectedOutflow.id) {
                        Toast.makeText(this, R.string.bank_noti_review_merge_same_account, Toast.LENGTH_SHORT).show()
                    } else {
                        confirmController.confirmMerged(inflowItem, outflowItem, selectedInflow, selectedOutflow, amount)
                    }
                }
            }
            .setNeutralButton(R.string.bank_noti_review_merge_transfer_action_manual) { _, _ ->
                val selectedInflow = assetAccounts.getOrNull(spinnerInflow.selectedItemPosition) ?: preselectedInflow
                val selectedOutflow = assetAccounts.getOrNull(spinnerOutflow.selectedItemPosition) ?: preselectedOutflow
                openManualEntryForMerge(inflowItem, outflowItem, selectedInflow, selectedOutflow, amount)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openManualEntryForMerge(
        inflowItem: LocalReviewQueue.ReviewItem,
        outflowItem: LocalReviewQueue.ReviewItem,
        inflowAcc: Account?,
        outflowAcc: Account?,
        amount: Double
    ) {
        val result = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.AMBIGUOUS,
            kind = "transfer",
            merchant = "계좌이체",
            amount = amount,
            leftAccountId = inflowAcc?.id,
            leftAccountTitle = inflowAcc?.title,
            rightAccountId = outflowAcc?.id,
            rightAccountTitle = outflowAcc?.title,
            source = BankNotificationClassifier.Source.TRANSFER,
            confidence = BankNotificationClassifier.THRESHOLD_AMBIGUOUS
        )
        openManualEntry(inflowItem, overrideResult = result, partnerItemId = outflowItem.id)
    }

    private fun findTransferPartner(item: LocalReviewQueue.ReviewItem): LocalReviewQueue.ReviewItem? =
        BankNotificationClassifier.findTransferPartner(item, adapter.itemsSnapshot())

    private fun findCardDuplicate(item: LocalReviewQueue.ReviewItem): LocalReviewQueue.ReviewItem? =
        BankNotificationClassifier.findCardDuplicate(item, adapter.itemsSnapshot())

    /**
     * A row that can be booked from the card without the form: fully resolved, not one leg of
     * a transfer (those book once via [이체 합치기]) and not an easy-pay echo of a card
     * notification (that would book the purchase twice). A leg the user linked to a monthly
     * expense or income is not a transfer after all, so it books on its own.
     */
    private fun isBookable(item: LocalReviewQueue.ReviewItem, result: BankNotificationClassifier.Result?): Boolean =
        result != null && result.isComplete &&
            (findTransferPartner(item) == null ||
                (result.reason == REASON_USER_MONTHLY_LINK && result.kind != "transfer")) &&
            findCardDuplicate(item) == null

    /** Confirm an AMBIGUOUS-but-complete row after showing the pair it will book. */
    private fun confirmReviewedRow(item: LocalReviewQueue.ReviewItem, result: BankNotificationClassifier.Result) {
        AlertDialog.Builder(this)
            .setTitle(R.string.bank_noti_review_confirm_as_is_title)
            .setMessage(
                getString(
                    R.string.bank_noti_review_confirm_as_is_msg,
                    result.merchant,
                    getString(R.string.bank_noti_review_amount_format, result.amount!!.toLong()),
                    result.leftAccountTitle,
                    result.rightAccountTitle
                )
            )
            .setPositiveButton(R.string.bank_noti_review_confirm) { _, _ -> confirmRow(item, result) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }



    private fun refresh() {
        adapter.reload()
        val empty = adapter.count == 0
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty) applyEmptyState()
        listView.visibility = if (empty) View.GONE else View.VISIBLE
        // Empty queue → clear the toolbar progress subtitle so it doesn't linger from a
        // prior session.
        if (empty) supportActionBar?.subtitle = null
    }

    /**
     * The empty queue is expected when no bank app is being watched (the user left the app
     * picker without ticking any), so say so and let a tap open the picker; otherwise the
     * plain "nothing to review" text.
     */
    private fun applyEmptyState() {
        if (!BankNotificationListener.isNotificationAccessGranted(this)) {
            // The system grant was revoked: no notification can arrive until it is back.
            emptyView.setText(R.string.bank_noti_review_empty_no_access)
            emptyView.setOnClickListener {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.bank_noti_access_settings_open_failed, Toast.LENGTH_LONG).show()
                }
            }
        } else if (LocalReviewGates.emptyBecauseNoApps(PreferenceManager.getDefaultSharedPreferences(this))) {
            emptyView.setText(R.string.bank_noti_review_empty_no_apps)
            emptyView.setOnClickListener {
                startActivity(
                    Intent(this, BankAppPickerActivity::class.java)
                        .putExtra(BankAppPickerActivity.EXTRA_FINANCE_FILTER, true)
                )
            }
        } else {
            emptyView.setText(R.string.bank_noti_review_empty)
            emptyView.setOnClickListener(null)
            emptyView.isClickable = false
        }
    }

    /**
     * Walk the queue, find rows without a cached classification, and run them serially.
     * Each completed row is persisted, then the adapter's matching position is rebound so
     * the badge / extracted line update without flickering the whole list.
     */
    private fun startClassificationPass() {
        classifyJob?.cancel()
        val pending = adapter.itemsSnapshot().filter { it.classificationJson == null }
        if (pending.isEmpty()) {
            supportActionBar?.subtitle = null
            classificationNotice.visibility = View.GONE
            return
        }
        // Issue #26: the engine depends on on-device AI availability. Right after install or
        // logout it is not known yet — check once before classifying, so a phone without AI
        // doesn't run (and fail) the AI engine.
        // Every entry waits, not only the first: a [재시도] tap while the check is still in
        // flight must not run the AI engine on a phone that turns out to have none. The
        // check always ends in a known status (errors map to UNAVAILABLE), so this cannot
        // loop; while one is running, the callback restarts the pass for the latest rows.
        val admitted = availabilityGate.admit(GenAiAvailability.check(this)) {
            if (!isFinishing && !isDestroyed &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                startClassificationPass()
            }
        }
        if (!admitted) return
        val total = pending.size
        // "AI 분류에 시간이 걸릴 수 있음" only applies to the AI engine.
        classificationNotice.visibility = if (LocalReviewDevice.usesAi(this)) View.VISIBLE else View.GONE
        classifyJob = lifecycleScope.launch {
            val thisPass = coroutineContext[Job]
            try {
                pending.forEachIndexed { index, item ->
                    // Re-read the row before each one: the user may have dismissed it since
                    // the snapshot, or linked it to a monthly item by hand, which must not be
                    // overwritten by the classifier's own answer.
                    val current = LocalReviewQueue.find(this@BankNotificationReviewActivity, item.id)
                    if (current == null || current.classificationJson != null) {
                        return@forEachIndexed
                    }
                    supportActionBar?.subtitle =
                        getString(R.string.bank_noti_review_classification_progress, index + 1, total)
                    val result = BankNotificationClassifier.classify(this@BankNotificationReviewActivity, item)
                    LocalReviewQueue.setClassification(
                        this@BankNotificationReviewActivity,
                        item.id,
                        result.toJson()
                    )
                    // Reload from disk so the row picks up its persisted classification on next
                    // render. Cheap because we only re-parse SharedPreferences JSON.
                    adapter.reload()
                }
                supportActionBar?.subtitle = null
            } finally {
                // A retry starts a new pass before the cancelled one unwinds: leave its notice.
                if (classifyJob === thisPass) classificationNotice.visibility = View.GONE
            }
            // A notification that arrived while this pass ran is not in its snapshot, and the
            // queue listener does not start a pass while one is running: run again for it,
            // or the row stays "확인 중…" until the screen is reopened.
            if (classifyJob === thisPass && adapter.itemsSnapshot().any { it.classificationJson == null }) {
                classifyJob = null
                startClassificationPass()
            }
        }
    }

    private inner class ReviewAdapter : BaseAdapter() {
        private var items: List<LocalReviewQueue.ReviewItem> = emptyList()

        fun reload() {
            items = LocalReviewQueue.getAll(this@BankNotificationReviewActivity)
            notifyDataSetChanged()
        }

        fun itemsSnapshot(): List<LocalReviewQueue.ReviewItem> = items

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@BankNotificationReviewActivity)
                .inflate(R.layout.item_bank_notification_review, parent, false)
            val item = items[position]
            bindRow(view, item)
            return view
        }

        private fun bindRow(view: View, item: LocalReviewQueue.ReviewItem) {
            val source = item.appLabel.ifBlank { item.packageName }
            view.findViewById<TextView>(R.id.noti_title).text =
                if (item.title.isNotBlank()) "[$source] ${item.title}" else "[$source]"
            view.findViewById<TextView>(R.id.noti_text).text = item.text
            view.findViewById<TextView>(R.id.noti_time).text =
                DateFormat.format("yyyy-MM-dd HH:mm:ss", item.time)

            view.findViewById<Button>(R.id.btn_dismiss).setOnClickListener {
                kr.blogspot.charlie0301.wimple.impl.AiLogConsentManager
                    .recordDismissal(this@BankNotificationReviewActivity)
                ShadowMode.onIgnored(this@BankNotificationReviewActivity, item.id, ShadowMode.VIA_DISMISS)
                LocalReviewQueue.removeById(this@BankNotificationReviewActivity, item.id)
                refresh()
            }
            view.findViewById<Button>(R.id.btn_manual_entry).setOnClickListener { btn ->
                val cached = BankNotificationClassifier.Result.fromJson(item.classificationJson)
                if (cached?.source == BankNotificationClassifier.Source.MONTHLY &&
                    cached.reason != REASON_USER_MONTHLY_LINK) {
                    // Task 4: the user is explicitly rejecting the monthly-item auto-match —
                    // don't let its fixed account pair leak into the manual form. Re-derive a
                    // suggestion from the notification text alone.
                    btn.isEnabled = false
                    reclassifyForManualEntry(item) { btn.isEnabled = true }
                } else {
                    openManualEntry(item)
                }
            }
            // Task 1: 월별연결 버튼
            view.findViewById<Button>(R.id.btn_monthly_link).setOnClickListener {
                showMonthlyLinkPicker(item)
            }

            applyClassificationToCard(view, item)
            applyConfirmButton(view, item)
            applyRetryButton(view, item)
            applyPairedTransferHint(view, item)
            applyCardDuplicateHint(view, item)
            applyBookingState(view, item)
        }

        /**
         * A row whose one-tap confirm is in flight shows "기록 중" and no buttons, so it can't
         * be booked twice. A row whose answer was lost (process died, timeout) says so and
         * keeps its buttons: the user checks Whooing, then dismisses or confirms again.
         */
        private fun applyBookingState(view: View, item: LocalReviewQueue.ReviewItem) {
            val hint = view.findViewById<TextView>(R.id.booking_hint)
            val badge = view.findViewById<TextView>(R.id.state_badge)
            val buttons = listOf(
                R.id.btn_dismiss, R.id.btn_retry, R.id.btn_monthly_link, R.id.btn_manual_entry,
                R.id.btn_confirm_as_is, R.id.btn_confirm
            )
            // Rows are recycled: a view that last showed an in-flight row has these hidden.
            val alwaysShown = listOf(R.id.btn_dismiss, R.id.btn_monthly_link, R.id.btn_manual_entry)
            when (ConfirmBookings.stateOf(item)) {
                ConfirmBookings.State.NONE -> {
                    hint.visibility = View.GONE
                    alwaysShown.forEach { view.findViewById<View>(it).visibility = View.VISIBLE }
                }
                ConfirmBookings.State.IN_FLIGHT -> {
                    badge.text = getString(R.string.bank_noti_review_state_booking)
                    setBadgePill(badge, STATE_COLOR_NEUTRAL)
                    hint.text = getString(R.string.bank_noti_review_booking_hint)
                    hint.visibility = View.VISIBLE
                    buttons.forEach { view.findViewById<View>(it).visibility = View.GONE }
                    view.findViewById<View>(R.id.layout_paired_transfer)?.visibility = View.GONE
                    view.findViewById<View>(R.id.layout_card_duplicate)?.visibility = View.GONE
                }
                ConfirmBookings.State.UNKNOWN -> {
                    badge.text = getString(R.string.bank_noti_review_state_booking_unknown)
                    setBadgePill(badge, STATE_COLOR_AMBIGUOUS)
                    hint.text = getString(R.string.bank_noti_review_booking_unknown_hint)
                    hint.visibility = View.VISIBLE
                    alwaysShown.forEach { view.findViewById<View>(it).visibility = View.VISIBLE }
                }
            }
        }

        /**
         * Easy-pay notification (네이버페이 …) whose purchase the card company also notified:
         * flag it and offer to drop it, since confirming both would book the purchase twice.
         */
        private fun applyCardDuplicateHint(view: View, item: LocalReviewQueue.ReviewItem) {
            val layout = view.findViewById<View>(R.id.layout_card_duplicate) ?: return
            val dropBtn = view.findViewById<Button>(R.id.btn_drop_duplicate)
            if (findCardDuplicate(item) == null) {
                layout.visibility = View.GONE
                dropBtn?.setOnClickListener(null)
                return
            }
            layout.visibility = View.VISIBLE
            dropBtn?.setOnClickListener {
                ShadowMode.onIgnored(this@BankNotificationReviewActivity, item.id, ShadowMode.VIA_DROP_DUPLICATE)
                LocalReviewQueue.removeById(this@BankNotificationReviewActivity, item.id)
                refresh()
            }
        }

        /**
         * Task 3a: 큐 내에 이 알림과 금액 거의 동일하고 시각 차이 10분 이내인 다른 알림이
         * 있으면 이체 가능성 힌트 TextView를 표시한다.
         */
        private fun applyPairedTransferHint(view: View, item: LocalReviewQueue.ReviewItem) {
            val layout = view.findViewById<View>(R.id.layout_paired_transfer) ?: return
            val mergeBtn = view.findViewById<Button>(R.id.btn_merge_transfer)

            val partner = findTransferPartner(item)
            if (partner == null) {
                layout.visibility = View.GONE
                mergeBtn?.setOnClickListener(null)
                return
            }

            layout.visibility = View.VISIBLE
            mergeBtn?.setOnClickListener {
                handleMergeTransfer(item, partner)
            }
        }

        /**
         * Show the [재시도] button only when the cached result was UNPARSED or ERROR. READY
         * and AMBIGUOUS rows already have a usable suggestion — re-running inference there
         * would just churn the model. Pre-classify rows hide it too (the running pass will
         * land a result on its own).
         */
        private fun applyRetryButton(view: View, item: LocalReviewQueue.ReviewItem) {
            val retryBtn = view.findViewById<Button>(R.id.btn_retry)
            val result = BankNotificationClassifier.Result.fromJson(item.classificationJson)
            val canRetry = result?.state == BankNotificationClassifier.State.UNPARSED
                || result?.state == BankNotificationClassifier.State.ERROR
            if (canRetry) {
                retryBtn.visibility = View.VISIBLE
                retryBtn.setOnClickListener { retryClassification(item) }
            } else {
                retryBtn.visibility = View.GONE
                retryBtn.setOnClickListener(null)
            }
        }

        /**
         * READY + bookable → [확정] (one tap). AMBIGUOUS + bookable → [이대로 확정], which asks
         * first: every field is filled but the cascade wasn't sure, e.g. a card match whose
         * category came from the keyword dictionary. Transfer legs and easy-pay duplicates get
         * neither (see [isBookable]).
         */
        private fun applyConfirmButton(view: View, item: LocalReviewQueue.ReviewItem) {
            val confirmBtn = view.findViewById<Button>(R.id.btn_confirm)
            val reviewBtn = view.findViewById<Button>(R.id.btn_confirm_as_is)
            val result = BankNotificationClassifier.Result.fromJson(item.classificationJson)
            val bookable = isBookable(item, result)
            val ready = bookable && result!!.state == BankNotificationClassifier.State.READY
            val asIs = bookable && result!!.state == BankNotificationClassifier.State.AMBIGUOUS
            confirmBtn.visibility = if (ready) View.VISIBLE else View.GONE
            confirmBtn.setOnClickListener(if (ready) View.OnClickListener { confirmRow(item, result!!) } else null)
            reviewBtn.visibility = if (asIs) View.VISIBLE else View.GONE
            reviewBtn.setOnClickListener(if (asIs) View.OnClickListener { confirmReviewedRow(item, result!!) } else null)
        }

        private fun applyClassificationToCard(view: View, item: LocalReviewQueue.ReviewItem) {
            val badge = view.findViewById<TextView>(R.id.state_badge)
            val extractedSection = view.findViewById<View>(R.id.extracted_section)
            val extracted = view.findViewById<TextView>(R.id.extracted_line)
            val accountPair = view.findViewById<TextView>(R.id.account_pair_line)

            val result = BankNotificationClassifier.Result.fromJson(item.classificationJson)

            // Three display modes:
            //  - Pending (no cached JSON yet): "Checking…" badge, extracted/pair hidden.
            //  - Result with extracted fields: show badge + merchant·amount line + suggested
            //    account pair (if the cascade resolved one or both accounts).
            //  - Result with no extracted fields: show state badge only (e.g., UNPARSED on
            //    novel notification with no candidates).
            if (item.classificationJson == null) {
                badge.text = getString(R.string.bank_noti_review_state_classifying)
                setBadgePill(badge, STATE_COLOR_NEUTRAL)
                extractedSection?.visibility = View.GONE
                accountPair.visibility = View.GONE
                return
            }

            val (label, color) = when (result?.state) {
                BankNotificationClassifier.State.READY ->
                    getString(R.string.bank_noti_review_state_ready) to STATE_COLOR_READY
                BankNotificationClassifier.State.AMBIGUOUS ->
                    getString(R.string.bank_noti_review_state_ambiguous) to STATE_COLOR_AMBIGUOUS
                BankNotificationClassifier.State.UNPARSED ->
                    getString(R.string.bank_noti_review_state_unparsed) to STATE_COLOR_UNPARSED
                BankNotificationClassifier.State.ERROR, null ->
                    getString(R.string.bank_noti_review_state_error) to STATE_COLOR_ERROR
            }
            badge.text = label
            setBadgePill(badge, color)

            if (result != null && result.merchant != null && result.amount != null) {
                val amountStr = getString(
                    R.string.bank_noti_review_amount_format,
                    result.amount.toLong()
                )
                extracted.text = "${result.merchant}  $amountStr"
                extractedSection?.visibility = View.VISIBLE
            } else {
                extractedSection?.visibility = View.GONE
            }

            // Show account pair when at least one side is resolved. The classifier's category
            // fallback chain (similarity → keyword dictionary → AI classification against the
            // user's own account list) fills the other side in almost all cases; this label is
            // only a last resort for the rare case every fallback failed (e.g. the user has no
            // matching category accounts at all).
            val hasAnyAccount = result != null &&
                (result.leftAccountTitle != null || result.rightAccountTitle != null)
            if (hasAnyAccount) {
                val unresolved = getString(R.string.bank_noti_review_category_unresolved)
                val left = result!!.leftAccountTitle ?: unresolved
                val right = result.rightAccountTitle ?: unresolved
                val pair = getString(R.string.bank_noti_review_account_pair, left, right)
                val sourceTag = when (result.source) {
                    BankNotificationClassifier.Source.MAPPING ->
                        " · ${getString(R.string.bank_noti_review_source_mapping)}"
                    BankNotificationClassifier.Source.AI_SIMILARITY ->
                        " · ${getString(R.string.bank_noti_review_source_ai)}"
                    BankNotificationClassifier.Source.TRANSFER ->
                        " · ${getString(R.string.bank_noti_review_source_transfer)}"
                    BankNotificationClassifier.Source.MONTHLY ->
                        " · ${getString(R.string.bank_noti_review_source_monthly)}"
                    BankNotificationClassifier.Source.ACCOUNT_DIRECT ->
                        " · 직접매칭"
                    BankNotificationClassifier.Source.NONE -> ""
                }
                accountPair.text = pair + sourceTag
                accountPair.visibility = View.VISIBLE
            } else {
                accountPair.visibility = View.GONE
            }
        }

        private fun setBadgePill(badge: TextView, color: Int) {
            val density = badge.context.resources.displayMetrics.density
            val drawable = android.graphics.drawable.GradientDrawable()
            drawable.cornerRadius = density * 20f
            drawable.setColor(color)
            badge.background = drawable
        }
    }

    companion object {
        /** A monthly link the user made by hand, as opposed to an automatic monthly match. */
        const val REASON_USER_MONTHLY_LINK = "user_monthly_link"

        // Inline ARGB constants — Material chip colors would be cleaner but pulling in the
        // chip library for four badges isn't worth the dependency cost. These match the
        // semantic palette in values/colors.xml roughly.
        private const val STATE_COLOR_NEUTRAL = 0xFF757575.toInt()  // grey
        private const val STATE_COLOR_READY = 0xFF2E7D32.toInt()    // green 800
        private const val STATE_COLOR_AMBIGUOUS = 0xFFB45309.toInt() // @color/state_attention: white text on it
        private const val STATE_COLOR_UNPARSED = 0xFF6A1B9A.toInt()  // purple 800
        private const val STATE_COLOR_ERROR = 0xFFC62828.toInt()     // red 800

        private const val KEY_AI_REVIEW_TUTORIAL_SHOWN = "pref_aiReviewTutorialShown"
        const val EXTRA_SHOW_TUTORIAL = "show_tutorial"
    }
}
