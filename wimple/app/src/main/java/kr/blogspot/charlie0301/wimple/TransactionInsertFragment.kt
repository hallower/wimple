package kr.blogspot.charlie0301.wimple


import android.content.Context
import android.os.Bundle
import android.os.Message
import androidx.preference.PreferenceManager
import android.graphics.Typeface
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.View.OnClickListener
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView.OnItemClickListener
import android.widget.ArrayAdapter
import android.widget.TextView
import kr.blogspot.charlie0301.wimple.databinding.FragmentTransactionInsertTabBinding
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier
import kr.blogspot.charlie0301.wimple.impl.ClassifierEngineSelector
import kr.blogspot.charlie0301.wimple.impl.LocalReviewQueue
import kr.blogspot.charlie0301.wimple.impl.ShadowMode
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.Calculator
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.impl.util.KoreanWordSearch
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.widget.AccountExpandableListAdapter
import kr.blogspot.charlie0301.wimple.widget.DatePickerFragment
import java.util.*
import kotlin.collections.ArrayList


class TransactionInsertFragment : androidx.fragment.app.Fragment(), IWimpleFragment {

    private val wimple = WimpleImpl.getInstance()
    private var _binding: FragmentTransactionInsertTabBinding? = null
    private val binding get() = _binding!!

    // Widget
    private lateinit var leftAccountListAdapter: AccountExpandableListAdapter
    private lateinit var rightAccountListAdapter: AccountExpandableListAdapter

    private var datePicker: DatePickerFragment = DatePickerFragment()

    private lateinit var adapterLatestItems: ArrayAdapter<Item>
    private var latestItems : ArrayList<Item> = ArrayList()
    private var editingItem: Item? = null
    private var toolMode = CurrentToolMode.INSERT

    private var selected: Item? = null

    // Review-queue prefill state. Account ids are deferred until after GET_ALL_ACCOUNT_RECEIVED
    // populates the adapters (initial value during onViewCreated is empty); review-session
    // ids are kept until the user submits the form so we can close the loop on success.
    private var pendingLeftAccountId: String? = null
    private var pendingRightAccountId: String? = null
    private var activeReviewItemId: String? = null

    /**
     * The review row as it was when Save was pressed. The answer is matched to it, not to
     * whatever row the form holds when the answer arrives: a row opened meanwhile used to
     * be learned from and removed in place of the one booked, which then stayed queued.
     */
    private data class SubmittedReview(
        val itemId: String,
        val partnerItemId: String?,
        val merchant: String?,
        val kind: String?,
        val notificationText: String?,
        val notificationTitle: String?,
        val left: Account?,
        val right: Account?,
        val finalMerchant: String,
        val amount: Double
    )
    private var submittedReview: SubmittedReview? = null
    /**
     * The queue row whose entry was on its way when the screen was rebuilt. The answer comes
     * to the new screen, which must still close that row, or it is offered for booking again.
     */
    private var submittedBeforeRebuild: String? = null
    // A prefill arrived after Save was pressed: the form holds that one now, not the booked one.
    private var prefilledSinceSubmit = false
    private var activeReviewPartnerItemId: String? = null
    private var activeReviewMerchant: String? = null
    private var activeReviewKind: String? = null
    // Original bank-notification body kept around for the success path so we can persist a
    // (body → user-confirmed extraction) shot to ExtractionExampleDBHandler. Only retained
    // for the duration of the review session — wiped in closeReviewSessionOnSuccess().
    private var activeReviewNotificationText: String? = null
    // Notification title (e.g., "[KB카드] 출금"). Persisted alongside the body in the same
    // few-shot row so the extract prompt can show Title+Body in shots — matching the live
    // notification format and removing the prior format inconsistency. Optional: many bank
    // notifications carry a meaningful title, but UNPARSED rows can lack one and that's
    // fine (empty title is a valid stored value).
    private var activeReviewNotificationTitle: String? = null

    // Inside a review session ([activeReviewItemId] != null) the frequent-item pick
    // refines the item label only — amount, date, and both accounts stay whatever they
    // currently are. This is stricter than the earlier "AI prefilled this" per-field
    // locks: those only protected fields the AI happened to fill, so a UNPARSED row
    // followed by a frequent-item pick would still see accounts/amount cascade. The
    // user-visible contract is now "in review mode, frequent-item is title-only" with
    // no per-field nuance. Outside a review session the cascade runs in full as before.

    private val amountValue: Double
        get() {
            val amount: Double
            try {
                amount =
                    DateFormatUtils.getNumberFormat().parse(binding.insertAmount.text.toString())
                        ?.toDouble() ?: -1.0
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Amount parsing error : " + binding.insertAmount.text)
                return -1.0
            }

            return amount
        }

    // Data
    private enum class CurrentToolMode {
        INSERT, EDITING, MONTHLY_INSERT
    }
    //private boolean isFirstTimeForUniqueFiltering = true;

    /**
     * onAttach() > onCreate() > onCreateView() > onActivityCreated() > onStart() > onResume()
     * onPause() > onStop() > onDestroyView() > onDestroy() > onDetach()
     */

    override fun onResume() {
        Log.i(LOG_TAG, "onResume()")
        this.initWimple()
        super.onResume()
    }

    private fun initWimple() {
        Log.i(LOG_TAG, "initWimple()")

        binding.tiUpdateNotification.visibility = View.VISIBLE
        binding.tiListNotificationText.text = this.resources.getString(R.string.update_latest_items)

        this.wimple.setApplicationContext(context)
        this.wimple.getAllAccounts(DateFormatUtils.getServerDateFormat().format(this.datePicker.selectedDate), false)
        this.wimple.latestItems
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?,
                              savedInstanceState: Bundle?): View? {

        Log.i(LOG_TAG, "onCreateView()")
        _binding = FragmentTransactionInsertTabBinding.inflate(inflater, container, false)
        val view = binding.root

        //synchronized(TransactionInsertFragment.class){
        if (padRIDs.isEmpty()) {
            val ar = this.requireContext().resources.obtainTypedArray(R.array.number_buttons)
            for (cnt in 0 until ar.length()) padRIDs.add(ar.getResourceId(cnt, 0))
            ar.recycle()
        }
        //}

        return view
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        Log.i(LOG_TAG, "onViewCreated()")
        super.onViewCreated(view, savedInstanceState)

        // To show previous data during new data dispatching without any GUI display delay.
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(this.requireContext())
        val isNeedDisableMemo = sharedPref.getBoolean(SettingsFragment.KEY_DISABLE_MEMO, true)
        if (isNeedDisableMemo) {
            binding.insertMemoWindow.visibility = View.GONE
        }
        dockBesideFloatingButton()

        binding.tiUpdateNotification.visibility = View.GONE

        this.setupDate()

        this.setupAccountLists()

        this.setupTitleAndSubmit()

        this.setupLatestItems()

        this.setupButtons()

        cal.setListener { amount ->
            val text = DateFormatUtils.getDecimalFormat().format(amount)
            calculatorText = text
            binding.insertAmount.setText(text)
        }
        // The calculator is shared by every instance of this form; a new form starts from
        // zero rather than from the digits typed into the previous one. A form the system
        // rebuilds (dark mode, font size) gets its amount text back, so its digits stay too.
        if (savedInstanceState == null) cal.clear()

        // Apply review-queue prefill (title + amount from the cached classification) if the
        // fragment was opened via BankNotificationReviewActivity → "수동 입력". Args are
        // cleared after read so a config change rebuild doesn't re-stomp user edits.
        consumePrefillArguments()
        restoreFormState(savedInstanceState)

        //initWimple();
    }

    /**
     * What the screen alone does not keep when the system rebuilds the form (dark mode, font
     * size, the app brought back after its process was ended): the title and amount came
     * back, but the form was a new entry again. Saving an entry being edited then booked it
     * a second time, and an entry made from a bank notification left that notification
     * waiting in the queue.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TOOL_MODE, toolMode.name)
        editingItem?.id?.let { outState.putString(STATE_EDITING_ID, it) }
        // A new entry still dated today stays "today": brought back the next morning, the
        // form would otherwise book on yesterday without a word.
        val day = datePicker.selectedDate
        if (toolMode != CurrentToolMode.INSERT || activeReviewItemId != null ||
            DateFormatUtils.getServerDateString(day) != DateFormatUtils.getCurrentDateString()) {
            outState.putLong(STATE_DATE, day)
        }
        (submittedReview?.itemId ?: submittedBeforeRebuild)?.let { outState.putString(STATE_SUBMITTED, it) }
        fun chosen(adapter: AccountExpandableListAdapter, pending: String?): String? =
            pending ?: adapter.takeIf { it.isSelected }?.selected?.id?.takeIf { it.isNotEmpty() }
        if (::leftAccountListAdapter.isInitialized) {
            chosen(leftAccountListAdapter, pendingLeftAccountId)?.let { outState.putString(STATE_LEFT, it) }
        }
        if (::rightAccountListAdapter.isInitialized) {
            chosen(rightAccountListAdapter, pendingRightAccountId)?.let { outState.putString(STATE_RIGHT, it) }
        }
        outState.putBoolean(STATE_PREFILLED, prefilledSinceSubmit)
        activeReviewItemId?.let { id ->
            outState.putString(STATE_REVIEW_ID, id)
            outState.putString(STATE_REVIEW_PARTNER, activeReviewPartnerItemId)
            outState.putString(STATE_REVIEW_MERCHANT, activeReviewMerchant)
            outState.putString(STATE_REVIEW_KIND, activeReviewKind)
            outState.putString(STATE_REVIEW_TEXT, activeReviewNotificationText)
            outState.putString(STATE_REVIEW_TITLE, activeReviewNotificationTitle)
        }
    }

    private fun restoreFormState(state: Bundle?) {
        if (state == null || !state.containsKey(STATE_TOOL_MODE)) return
        val mode = runCatching { CurrentToolMode.valueOf(state.getString(STATE_TOOL_MODE).orEmpty()) }
            .getOrDefault(CurrentToolMode.INSERT)
        val editingId = state.getString(STATE_EDITING_ID)
        if (mode != CurrentToolMode.INSERT && !editingId.isNullOrEmpty()) {
            // Only the id of the entry being edited is sent with the change.
            editingItem = Item().apply { id = editingId }
            toolMode = mode
            setSubmitButton(mode)
        }
        if (state.containsKey(STATE_DATE)) setupItemDate(state.getLong(STATE_DATE))
        pendingLeftAccountId = state.getString(STATE_LEFT)
        pendingRightAccountId = state.getString(STATE_RIGHT)
        tryApplyPendingAccountSelection()
        prefilledSinceSubmit = state.getBoolean(STATE_PREFILLED, false)
        submittedBeforeRebuild = state.getString(STATE_SUBMITTED)
        state.getString(STATE_REVIEW_ID)?.let { id ->
            activeReviewItemId = id
            activeReviewPartnerItemId = state.getString(STATE_REVIEW_PARTNER)
            activeReviewMerchant = state.getString(STATE_REVIEW_MERCHANT)
            activeReviewKind = state.getString(STATE_REVIEW_KIND)
            activeReviewNotificationText = state.getString(STATE_REVIEW_TEXT)
            activeReviewNotificationTitle = state.getString(STATE_REVIEW_TITLE)
            applyNotificationPanel(activeReviewNotificationText, null, activeReviewNotificationTitle)
        }
    }

    private fun consumePrefillArguments() {
        val args = arguments ?: return
        val title = args.getString(WimpleActivity.EXTRA_PREFILL_TITLE)
        val amount = if (args.containsKey(WimpleActivity.EXTRA_PREFILL_AMOUNT))
            args.getDouble(WimpleActivity.EXTRA_PREFILL_AMOUNT)
        else null
        val date = if (args.containsKey(WimpleActivity.EXTRA_PREFILL_DATE))
            args.getLong(WimpleActivity.EXTRA_PREFILL_DATE)
        else null
        val leftId = args.getString(WimpleActivity.EXTRA_PREFILL_LEFT_ACCOUNT_ID)
        val rightId = args.getString(WimpleActivity.EXTRA_PREFILL_RIGHT_ACCOUNT_ID)
        val reviewItemId = args.getString(WimpleActivity.EXTRA_REVIEW_ITEM_ID)
        val reviewPartnerItemId = args.getString(WimpleActivity.EXTRA_REVIEW_PARTNER_ITEM_ID)
        val reviewMerchant = args.getString(WimpleActivity.EXTRA_REVIEW_MERCHANT)
        val reviewKind = args.getString(WimpleActivity.EXTRA_REVIEW_KIND)
        val notificationText = args.getString(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TEXT)
        val notificationSource = args.getString(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_SOURCE)
        val notificationTitle = args.getString(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TITLE)
        applyPrefill(
            title, amount, leftId, rightId,
            reviewItemId, reviewMerchant, reviewKind,
            notificationText, notificationSource, notificationTitle,
            reviewPartnerItemId, date
        )
        // Single-shot — clear so a config-change rebuild doesn't re-prefill over edits.
        args.remove(WimpleActivity.EXTRA_PREFILL_TITLE)
        args.remove(WimpleActivity.EXTRA_PREFILL_AMOUNT)
        args.remove(WimpleActivity.EXTRA_PREFILL_DATE)
        args.remove(WimpleActivity.EXTRA_PREFILL_LEFT_ACCOUNT_ID)
        args.remove(WimpleActivity.EXTRA_PREFILL_RIGHT_ACCOUNT_ID)
        args.remove(WimpleActivity.EXTRA_REVIEW_ITEM_ID)
        args.remove(WimpleActivity.EXTRA_REVIEW_PARTNER_ITEM_ID)
        args.remove(WimpleActivity.EXTRA_REVIEW_MERCHANT)
        args.remove(WimpleActivity.EXTRA_REVIEW_KIND)
        args.remove(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TEXT)
        args.remove(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_SOURCE)
        args.remove(WimpleActivity.EXTRA_REVIEW_NOTIFICATION_TITLE)
    }

    /**
     * Public hook so [WimpleActivity] can re-prefill an already-displayed instance of this
     * fragment when the review-queue activity returns via singleTask + CLEAR_TOP. The
     * onViewCreated arguments path covers fresh creation; this covers the same-instance case
     * where replaceWimpleFragment early-returns without re-applying arguments.
     *
     * Title/amount apply to views immediately (calculator value, EditText). Account ids may
     * arrive before [GET_ALL_ACCOUNT_RECEIVED][CommandID.GET_ALL_ACCOUNT_RECEIVED] populates
     * the adapters, so they're stashed in pending fields and applied either from the message
     * handler when the cache lands, or right now if the cache is already in.
     *
     * Review-session ids tag the form's next submit as belonging to a queue row, so the
     * success branch of [CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED] can remove the row and
     * upsert the user-confirmed account pair into [MerchantMappingDBHandler].
     */
    fun applyPrefill(
        title: String?,
        amount: Double?,
        leftAccountId: String? = null,
        rightAccountId: String? = null,
        reviewItemId: String? = null,
        reviewMerchant: String? = null,
        reviewKind: String? = null,
        notificationText: String? = null,
        notificationSource: String? = null,
        notificationTitle: String? = null,
        reviewPartnerItemId: String? = null,
        date: Long? = null
    ) {
        if (_binding == null) return
        prefilledSinceSubmit = true
        // A prefill is a new entry. Opened while an entry was being edited, the form stayed in
        // edit mode, and Save overwrote the entry being edited with the notification's.
        if (this.toolMode != CurrentToolMode.INSERT) {
            this.editingItem = null
            this.toolMode = CurrentToolMode.INSERT
            this.setSubmitButton(this.toolMode)
        }
        // A review row starts from a clean form: the same fragment instance is reused from
        // one row to the next, and a row with no merchant or amount must not inherit the
        // previous row's title, amount, date or accounts.
        if (!reviewItemId.isNullOrBlank()) resetForReviewPrefill()
        if (date != null && date > 0L) {
            this.datePicker.setDate(date)
        }
        if (!title.isNullOrBlank()) {
            binding.insertEntryTitle.setText(title)
            binding.insertEntryTitle.setSelection(binding.insertEntryTitle.text.length)
        }
        if (amount != null && amount > 0.0) {
            cal.setValue(amount)
        }
        pendingLeftAccountId = leftAccountId?.takeIf { it.isNotBlank() }
        pendingRightAccountId = rightAccountId?.takeIf { it.isNotBlank() }
        activeReviewItemId = reviewItemId?.takeIf { it.isNotBlank() }
        activeReviewPartnerItemId = reviewPartnerItemId?.takeIf { it.isNotBlank() }
        activeReviewMerchant = reviewMerchant?.takeIf { it.isNotBlank() }
        activeReviewKind = reviewKind?.takeIf { it.isNotBlank() }
        activeReviewNotificationText = notificationText?.takeIf { it.isNotBlank() }
        activeReviewNotificationTitle = notificationTitle?.takeIf { it.isNotBlank() }
        applyNotificationPanel(notificationText, notificationSource, notificationTitle)
        tryApplyPendingAccountSelection()
    }

    /**
     * Show or hide the original-notification panel above the form. We surface it whenever a
     * non-blank title or body arrives, even on UNPARSED rows that have no field prefill —
     * seeing the source is exactly what a user needs to fill the form by hand.
     *
     * Both title and body are shown: some banks carry the transaction amount only in the
     * title (e.g. Hana card "(결제) 19,900원" with the body holding just merchant +
     * 누적이용금액), so a body-only panel would hide the very number the user needs.
     */
    private fun applyNotificationPanel(text: String?, source: String?, title: String?) {
        if (_binding == null) return
        val body = text?.takeIf { it.isNotBlank() }
        // Drop a title that merely repeats the source label (e.g. "MG새마을금고") to avoid a
        // redundant line; keep meaningful titles like "(결제) 19,900원".
        val titleLine = title?.trim()?.takeIf { it.isNotEmpty() && it != source?.trim() }
        if (body == null && titleLine == null) {
            binding.reviewNotificationPanel.visibility = View.GONE
            return
        }
        val labelSource = source?.takeIf { it.isNotBlank() } ?: ""
        binding.reviewNotificationLabel.text = getString(
            R.string.review_notification_panel_label, labelSource
        )
        binding.reviewNotificationText.text = if (titleLine != null) {
            SpannableStringBuilder().apply {
                append(titleLine)
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (body != null) append("\n").append(body)
            }
        } else {
            body
        }
        binding.reviewNotificationPanel.visibility = View.VISIBLE
    }

    /**
     * (Re-)apply the AI-prefilled account ids whenever the adapters carry data. The pending
     * fields are NOT cleared on success — that's intentional. GET_ALL_ACCOUNT_RECEIVED fires
     * multiple times during a single review session (initial setupDate, onResume's
     * initWimple, any date-picker change), and each fire calls `adapter.clear()` which
     * wipes the visual selection. If we cleared pending after the first apply, subsequent
     * adapter reloads would leave the AI's choice as an empty selection in the list while
     * the title text might still hint at it — exactly the "AI account doesn't seem
     * selected" symptom. Holding pending across reloads lets us re-stamp the selection
     * each time, until the user explicitly overrides (account list tap clears pending) or
     * the review session ends (closeReviewSessionOnSuccess / clearForms reset pending).
     */
    private fun tryApplyPendingAccountSelection() {
        if (_binding == null) return
        if (!::leftAccountListAdapter.isInitialized || !::rightAccountListAdapter.isInitialized) return
        val left = pendingLeftAccountId
        if (left != null && leftAccountListAdapter.groupCount > 0) {
            selectLeftCategory(left)
        }
        val right = pendingRightAccountId
        if (right != null && rightAccountListAdapter.groupCount > 0) {
            selectRightCategory(right)
        }
    }

    /** The review session in the form, with the form's values as they are now. */
    private fun reviewInForm(): SubmittedReview? = activeReviewItemId?.let { id ->
        SubmittedReview(
            itemId = id,
            partnerItemId = activeReviewPartnerItemId,
            merchant = activeReviewMerchant,
            kind = activeReviewKind,
            notificationText = activeReviewNotificationText,
            notificationTitle = activeReviewNotificationTitle,
            left = this.leftAccountListAdapter.selected,
            right = this.rightAccountListAdapter.selected,
            finalMerchant = binding.insertEntryTitle.text?.toString()?.trim().orEmpty(),
            amount = this.amountValue
        )
    }

    /**
     * Called from the makeEntry success branch BEFORE the form is cleared. If this submit
     * came out of the review queue ([activeReviewItemId] is set), close the loop:
     *   1. Upsert the merchant→accounts mapping using the user's currently-selected
     *      accounts (which may differ from the AI suggestion if they corrected it — that's
     *      the "auto-learn the correction" path).
     *   2. Remove the row from [LocalReviewQueue].
     *   3. Clear the review fields so the next non-review submit doesn't re-fire this.
     */
    private fun closeReviewSessionOnSuccess() {
        val booked = submittedReview
            ?: submittedBeforeRebuild?.takeIf { it == activeReviewItemId }?.let { reviewInForm() }
            ?: return
        submittedReview = null
        submittedBeforeRebuild = null
        val itemId = booked.itemId
        val ctx = context
        if (ctx != null) {
            val kind = booked.kind
            // Bank/account names ("MG새마을금고", "입출금통장", "계좌이체") must not key a mapping or
            // a shot: every later notification from that bank would inherit this row's accounts.
            val accounts = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
            if (BankNotificationClassifier.isLearnable(ctx, booked.merchant, null, accounts,
                    ClassifierEngineSelector.current(ctx))
                && !kind.isNullOrBlank()) {
                val left = booked.left
                val right = booked.right
                if (left != null && right != null) {
                    MerchantMappingDBHandler(ctx).upsert(
                        booked.merchant!!, kind,
                        left.what, left.id,
                        right.what, right.id
                    )
                }
            }
            // Persist a (notification body → ground-truth extraction) shot using the form's
            // final values, since the user may have corrected merchant or amount. The shot
            // table is separate from the merchant mapping above — that one keys on merchant
            // for AI bypass, this one is keyed on body for prompt grounding.
            val notiText = booked.notificationText
            val finalMerchant = booked.finalMerchant
            val finalAmount = booked.amount.takeIf { it > 0.0 }?.toLong() ?: 0L
            if (!notiText.isNullOrBlank()
                && !kind.isNullOrBlank()
                && !BankNotificationClassifier.isUnlearnableMerchant(finalMerchant, null, accounts)
                && finalAmount > 0L) {
                ExtractionExampleDBHandler(ctx).upsert(
                    notiText, kind, finalMerchant, finalAmount,
                    notificationTitle = booked.notificationTitle.orEmpty()
                )
            }
            // Issue #26 shadow mode (debug, dev toggle): score the rule engine against this booking.
            if (booked.left != null && booked.right != null) {
                ShadowMode.onBooked(ctx, itemId, ShadowMode.VIA_MANUAL, kind, finalMerchant,
                    booked.amount.takeIf { it > 0.0 }, booked.left, booked.right, booked.partnerItemId)
            }
            LocalReviewQueue.removeById(ctx, itemId)
            booked.partnerItemId?.let {
                LocalReviewQueue.removeById(ctx, it)
            }
        }
        // The toolbar badge counts the queue; this row has just left it.
        (activity as? WimpleActivity)?.refreshReviewQueueBadge()
        // The form still holds this row: its session ends. A row opened since keeps its own.
        if (activeReviewItemId == itemId) endReviewSession()
    }

    /** Ends the review session the form is in, if any: what follows is an ordinary entry. */
    private fun endReviewSession() {
        activeReviewItemId = null
        activeReviewPartnerItemId = null
        activeReviewMerchant = null
        activeReviewKind = null
        activeReviewNotificationText = null
        activeReviewNotificationTitle = null
        pendingLeftAccountId = null
        pendingRightAccountId = null
        // Hide the source-notification panel so a follow-up non-review submit (re-using the
        // same fragment instance) doesn't show stale context above the empty form.
        if (_binding != null) {
            binding.reviewNotificationPanel.visibility = View.GONE
        }
    }

    private fun setupTitleAndSubmit() {

        binding.insertAmount.setOnEditorActionListener(TextView.OnEditorActionListener { textView, id, _ ->
            when (id) {
                EditorInfo.IME_ACTION_DONE -> {
                    this.setAmount(textView.text.toString())

                    val imm = this.requireActivity().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(this.requireView().windowToken, 0)

                    return@OnEditorActionListener true
                }
            }
            false
        })


        binding.btnSubmit.setOnClickListener(OnClickListener {
            binding.btnSubmit.isEnabled = false

            // An amount typed on the keyboard first; then a sum left unfinished on the pad
            // ("1200 + 300" without "=") is finished. The calculator writes the result into
            // the field itself, in the form the amount is read back in below.
            this.takeKeyboardAmount()
            cal.eq()

            if (!this.validateForms()) {
                binding.btnSubmit.isEnabled = true
                return@OnClickListener
            }

            // The form can be filled from the local cache before the session is loaded
            // again (the process was killed and the screen restored). A booking is refused
            // until then; say that, not "check the network", and keep what was typed.
            if (!this.wimple.isInitializedFinished) {
                binding.btnSubmit.isEnabled = true
                WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.ledger_not_ready))
                return@OnClickListener
            }

            val amount = this.amountValue
            /*
				if(amount < 0){
					btn_submit.setEnabled(true);
					Log.e(LOG_TAG, "Amount parsing error : " + insert_amount.getText());
					return;
				}*/

            if (this.toolMode == CurrentToolMode.EDITING) {
                // Stays in edit mode until the server answers: a failed modification can
                // then be retried as a modification, not booked again as a new entry.

                /*
					 * server doesn't receive yyyyMMdd.xxxx format
					String date = editingItem.getDateValue();
					if(datePicker.isDateChanged()){
						date = DateFormatUtils.getServerDateString(datePicker.getSelectedDate());
					}
					 */

                val res = this.wimple.modifyEntry(this.editingItem!!.id, DateFormatUtils.getServerDateString(this.datePicker.selectedDate),
                        this.leftAccountListAdapter.selected, this.rightAccountListAdapter.selected,
                        binding.insertEntryTitle.text.toString(), amount, binding.insertMemo.text.toString())
                if (!res) {
                    binding.btnSubmit.isEnabled = true
                    WimpleActivity.sm(CommandID.TOAST_LONG, this.resources.getString(R.string.modify_failed))
                } else {
                    binding.tiUpdateNotification.visibility = View.VISIBLE
                    binding.tiListNotificationText.text = this.resources.getString(R.string.modify_exist_item)
                }

            } else {
                prefilledSinceSubmit = false
                submittedBeforeRebuild = null
                submittedReview = reviewInForm()
                val res = this.wimple.makeEntry(this.datePicker.selectedDate,
                        this.leftAccountListAdapter.selected, this.rightAccountListAdapter.selected,
                        binding.insertEntryTitle.text.toString(), amount, binding.insertMemo.text.toString())

                if (!res) {
                    submittedReview = null
                    binding.btnSubmit.isEnabled = true
                    WimpleActivity.sm(CommandID.TOAST_LONG, this.resources.getString(R.string.insert_failed))
                } else {
                    binding.tiUpdateNotification.visibility = View.VISIBLE
                    binding.tiListNotificationText.text = this.resources.getString(R.string.insert_new_item)
                }
            }
        })
        this.setSubmitButton(this.toolMode)

        binding.insertEntryTitle.addTextChangedListener(object : TextWatcher {
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                filterLatestItems(s)
            }

            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}

            override fun afterTextChanged(s: Editable) {}
        })
    }

    private fun filterLatestItems(s: CharSequence) {
        var changed = s.toString().trim { it <= ' ' }
        // "커피(스타벅스)" is looked up as "커피": cutting one more character, meant for the
        // space of "커피 (스타벅스)", made it "커" and listed every item starting with 커.
        if (changed.indexOf("(") > 0) {
            changed = changed.substring(0, changed.indexOf("(")).trim { it <= ' ' }
        }

        if (changed.isEmpty()) {
            resetLatestItems(latestItems)
        } else {
            val foundItems: ArrayList<Item> = ArrayList()
            for (item in latestItems) {
                if (KoreanWordSearch.matchString(item.item, changed)) {
                    foundItems.add(item)
                }
            }

            foundItems.sortWith { item1, item2 -> item1.item.length.compareTo(item2.item.length) }
            resetLatestItems(foundItems)
        }
    }

    private fun setupLatestItems() {

        // The adapter keeps a list of its own: on the list it shows, a filter clears and
        // refills; given latestItems itself, a filter after the view was made again cleared
        // the items it was meant to filter.
        this.adapterLatestItems = ArrayAdapter(this.requireContext(), R.layout.list_frequent_entries, R.id.list_frequent_entry_name, ArrayList(latestItems))
        binding.insertFrequentItems.adapter = this.adapterLatestItems
        binding.insertFrequentItems.onItemClickListener = OnItemClickListener { _, _, position, _ -> this.selectLatestItem(position) }

        binding.insertTitleClear.setOnClickListener {
            // In a review session, the user is correcting the AI-extracted title against the
            // notification panel above; the amount, date, and selected accounts are still
            // valid context. Clearing the entire form would force them to redo prefill that
            // the cascade already resolved. Clear just the title — clearForms remains the
            // X-button behavior in normal entry mode.
            if (activeReviewItemId != null) {
                binding.insertEntryTitle.setText("")
            } else {
                this.clearForms()
            }
        }
    }

    private fun setupButtons() {
        val buttons = arrayOfNulls<TextView>(padRIDs.size)
        for (i in padRIDs.indices) {
            buttons[i] = this.requireView().findViewById<View>(padRIDs[i]) as TextView
            buttons[i]!!.setOnClickListener { v ->
                // remove virtual keyboard
                binding.insertEntryTitle.clearFocus()
                binding.insertMemo.clearFocus()
                // The pad continues from what the keyboard typed, not from what the
                // calculator last knew.
                takeKeyboardAmount()

                when (v.id) {

                    // I don't know why numbersRIDS[] is not suitable for this.
                    R.id.insert_pad_10 -> cal.zero()
                    R.id.insert_pad_1 -> cal.shift(1)
                    R.id.insert_pad_2 -> cal.shift(2)
                    R.id.insert_pad_3 -> cal.shift(3)
                    R.id.insert_pad_4 -> cal.shift(4)
                    R.id.insert_pad_5 -> cal.shift(5)
                    R.id.insert_pad_6 -> cal.shift(6)
                    R.id.insert_pad_7 -> cal.shift(7)
                    R.id.insert_pad_8 -> cal.shift(8)
                    R.id.insert_pad_9 -> cal.shift(9)
                    R.id.insert_pad_100 -> cal.zeroTwice()

                    R.id.insert_pad_point -> cal.point()
                    R.id.insert_pad_plus -> cal.plus()
                    R.id.insert_pad_minus -> cal.minus()
                    R.id.insert_pad_multiply -> cal.multiply()
                    R.id.insert_pad_divide -> cal.divide()
                    R.id.insert_pad_eq -> cal.eq()
                    R.id.insert_pad_clear -> cal.clear()
                    R.id.insert_pad_back -> cal.shiftBack()
                }
            }
        }
    }

    private fun setupDate() {
        this.datePicker.setTextViewWidget(binding.insertDate)
        this.datePicker.setOnDateSetListener(object : DatePickerFragment.OnDateSetListener {
            override fun onDateSet(date: Long?) {
                this@TransactionInsertFragment.setupItemDate(date)
            }
        })
        binding.insertDate.setOnClickListener {
            // A second tap before the first dialog was up added the same fragment twice,
            // which ends the app. showNow adds it at once, so the second tap sees it.
            if (!this.datePicker.isAdded) this.datePicker.showNow(this.parentFragmentManager, "itemDate")
        }
        this.setupItemDate(Calendar.getInstance().timeInMillis)

        // A calendar day, not 24 hours: where clocks change, a day can be 23 or 25 hours.
        binding.insertYesterday.setOnClickListener {
            this.setupItemDate(shiftDays(this.datePicker.selectedDate, -1))
        }

        binding.insertTomorrow.setOnClickListener {
            this.setupItemDate(shiftDays(this.datePicker.selectedDate, 1))
        }
    }

    private fun shiftDays(date: Long, days: Int): Long =
        Calendar.getInstance().apply { timeInMillis = date; add(Calendar.DAY_OF_MONTH, days) }.timeInMillis

    private fun setupAccountLists() {
        binding.insertCategoryLeftTitle.background.alpha = 200
        this.leftAccountListAdapter = AccountExpandableListAdapter(this.context)
        binding.insertCategoryLeft.setAdapter(this.leftAccountListAdapter)

        binding.insertCategoryLeft.setOnChildClickListener { _, _, groupPosition, childPosition, id ->
            this.leftAccountListAdapter.setSelected(groupPosition, childPosition, id)
            binding.insertCategoryLeftTitle.text = (this.leftAccountListAdapter.getChild(groupPosition, childPosition) as Account).title
            // Clear pending so the next GET_ALL_ACCOUNT_RECEIVED adapter reload doesn't
            // re-stamp the AI's earlier suggestion back into the visual selection. The
            // frequent-item cascade is already gated off in review-session mode, so no
            // separate lock state is needed here.
            pendingLeftAccountId = null
            false
        }
//        binding.insertCategoryLeftTitle.addOnLayoutChangeListener { _: View, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int ->
//            val selectedID = this.leftAccountListAdapter.selected.id
//            if (selectedID.isNotEmpty()) {
//                for (idx in 0 until this.leftAccountListAdapter.groupCount)
//                    binding.insertCategoryLeftTitle.collapseGroup(idx)
//
//                if (!this.selectLeftCategory(selectedID)) {
//                    WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_account_update_retry))
//                }
//            }
//        }

        binding.insertCategoryRightTitle.background.alpha = 200
        this.rightAccountListAdapter = AccountExpandableListAdapter(this.context)
        binding.insertCategoryRight.setAdapter(this.rightAccountListAdapter)

        binding.insertCategoryRight.setOnChildClickListener { _, _, groupPosition, childPosition, id ->
            this.rightAccountListAdapter.setSelected(groupPosition, childPosition, id)
            binding.insertCategoryRightTitle.text = (this.rightAccountListAdapter.getChild(groupPosition, childPosition) as Account).title
            // Mirror the left-side handler — clear pending so an adapter reload doesn't
            // undo the user's pick.
            pendingRightAccountId = null
            false
        }
//        binding.insertCategoryRight.addOnLayoutChangeListener { _: View, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int, _: Int ->
//            val selectedID = this.rightAccountListAdapter.selected.id
//            if (selectedID.isNotEmpty()) {
//                for (idx in 0 until this.rightAccountListAdapter.groupCount)
//                    binding.insertCategoryRight.collapseGroup(idx)
//
//                if (!this.selectRightCategory(selectedID)) {
//                    WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_account_update_retry))
//                }
//            }
//        }
    }

    private fun setupItemDate(date: Long?) {
        this.datePicker.setDate(date)
        this.wimple.getAllAccounts(DateFormatUtils.getServerDateFormat().format(this.datePicker.selectedDate), false)
    }

    private fun setAmount(amount: String) {
        cal.setValue(parseTypedAmount(amount))
    }

    /**
     * What the calculator last wrote into the amount field. Text that differs from it was
     * typed on the keyboard and is not known to the calculator yet.
     */
    private var calculatorText: String? = null

    private fun takeKeyboardAmount() {
        val shown = binding.insertAmount.text.toString()
        if (shown != calculatorText) setAmount(shown)
    }

    /**
     * The amount in a text typed or edited by hand. The field shows amounts with the phone's
     * own separators, so that reading is tried first; a plain "1234.5" is the fallback.
     */
    private fun parseTypedAmount(text: String): Double {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0.0
        val position = java.text.ParsePosition(0)
        val parsed = try {
            DateFormatUtils.getDecimalFormat().parse(trimmed, position)
        } catch (e: Exception) {
            null
        }
        if (parsed != null && position.index == trimmed.length) return parsed.toDouble()
        return trimmed.replace(",", "").toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
    }

    private fun setAmount(amount: Double) {
        cal.setValue(amount)
    }

    private fun selectLatestItem(position: Int) {

        try {
            this.selected = this.adapterLatestItems.getItem(position)
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(LOG_TAG, "Failed to select latest Item!!!, position=$position")
            return
        }

        if (this.selected == null)
            return

        var title = binding.insertEntryTitle.text.toString()
        var inlineMemo = ""

        val pos = title.indexOf("(")
        if (pos > 0) {
            inlineMemo = title.substring(pos)
            title = title.substring(0, pos)
        }

        if (0 != title.compareTo(this.selected!!.item)) {
            binding.insertEntryTitle.setText("${this.selected!!.item}$inlineMemo")
            binding.insertEntryTitle.setSelection(binding.insertEntryTitle.text.length)
        }
        // Inside a review session the cascade is selective:
        //   - amount stays (bank-notification ground truth or user's session input)
        //   - asset/liability/capital side of the account pair stays (the AI-recognized
        //     "from/to" account — frequent-item should not silently move money between
        //     accounts)
        //   - expense/income side of the account pair DOES update (that side IS the
        //     item category for the entry; refining the item via frequent-item means
        //     the user wants that side to follow)
        //   - empty/unselected sides also cascade so a UNPARSED row with no AI account
        //     suggestions can still be completed quickly from a frequent pick.
        // Outside a review session both sides cascade as before.
        val inReviewSession = activeReviewItemId != null
        if (!inReviewSession) {
            this.setAmount(this.selected!!.amount)
        }
        if (shouldCascadeAccountSide(inReviewSession, leftAccountListAdapter, WHAT_LEFT_ITEM)) {
            this.selectLeftCategory(this.selected!!.leftAccountID)
        }
        if (shouldCascadeAccountSide(inReviewSession, rightAccountListAdapter, WHAT_RIGHT_ITEM)) {
            this.selectRightCategory(this.selected!!.rightAccountID)
        }
    }

    /**
     * Decide whether the frequent-item cascade should update one side of the
     * account pair. Outside a review session the cascade always runs (legacy
     * behavior). Inside a review session the side is allowed to cascade only
     * when it is currently empty (nothing to protect) or its current selection
     * is on the expense/income column ([itemSideWhat] matches the side's
     * "비용" or "수익" what-string). Asset/liability/capital selections stay
     * locked so the AI-recognized "from/to" account doesn't get silently
     * stomped.
     */
    private fun shouldCascadeAccountSide(
        inReviewSession: Boolean,
        adapter: kr.blogspot.charlie0301.wimple.widget.AccountExpandableListAdapter,
        itemSideWhat: String
    ): Boolean {
        if (!inReviewSession) return true
        if (!adapter.isSelected) return true
        val what = adapter.selected?.what.orEmpty()
        return what.isEmpty() || what == itemSideWhat
    }

    private fun setEntry(entry: Item) {
        selected = entry
        binding.insertEntryTitle.setText(entry.item)
        // A monthly item has no memo: the last edited entry's, hidden by default, was booked with it.
        binding.insertMemo.setText(if (entry is Entry) entry.memo else "")
        this.setAmount(entry.amount)

        if (this.toolMode == CurrentToolMode.EDITING) {
            this.datePicker.setDate(entry.date)
        } else {
            val today = Calendar.getInstance()
            today.set(Calendar.HOUR_OF_DAY, 0)
            this.datePicker.setDate(today.timeInMillis)
        }

        this.selectCategory(entry)
    }

    private fun selectLeftCategory(leftAccountID: String): Boolean {
        val selectedLeftGroup = this.leftAccountListAdapter.setSelected(leftAccountID)
        if (selectedLeftGroup == -1) {
            Log.e(LOG_TAG, "Can't select left category!!!, $leftAccountID")
            // An account not listed (closed, or not open on this date) leaves the side empty:
            // keeping the one chosen before booked the entry on it.
            this.leftAccountListAdapter.clearSelection()
            binding.insertCategoryLeftTitle.text = this.resources.getString(R.string.insert_left_accounts)
            return false
        }

        //insert_category_right.requestFocusFromTouch()
        binding.insertCategoryLeft.expandGroup(selectedLeftGroup)
        binding.insertCategoryLeft.setSelection(selectedLeftGroup)
        binding.insertCategoryLeft.setSelectedChild(selectedLeftGroup, this.leftAccountListAdapter.selectedChildPosition, true)
        binding.insertCategoryLeftTitle.text = (this.leftAccountListAdapter.getChild(selectedLeftGroup, this.leftAccountListAdapter.selectedChildPosition) as Account).title
        return true
    }

    private fun selectRightCategory(rightAccountID: String): Boolean {
        val selectedRightGroup = this.rightAccountListAdapter.setSelected(rightAccountID)
        if (selectedRightGroup == -1) {
            Log.e(LOG_TAG, "Can't select right category!!!, $rightAccountID")
            this.rightAccountListAdapter.clearSelection()
            binding.insertCategoryRightTitle.text = this.resources.getString(R.string.insert_right_accounts)
            return false
        }

        //insert_category_right.requestFocusFromTouch()
        binding.insertCategoryRight.expandGroup(selectedRightGroup)
        binding.insertCategoryRight.setSelection(selectedRightGroup)
        binding.insertCategoryRight.setSelectedChild(selectedRightGroup, this.rightAccountListAdapter.selectedChildPosition, true)
        binding.insertCategoryRightTitle.text = (this.rightAccountListAdapter.getChild(selectedRightGroup, this.rightAccountListAdapter.selectedChildPosition) as Account).title
        return true
    }

    private fun selectCategory(entry: Item) {
        this.selectLeftCategory(entry.leftAccountID)
        this.selectRightCategory(entry.rightAccountID)
    }

    private fun validateForms(): Boolean {
        if (binding.insertEntryTitle.text.toString().isEmpty()) {
            Log.e(LOG_TAG, "Invalid entry title.")
            WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_invalid_title))
            return false
        }

        if (binding.insertAmount.text.toString().isEmpty()) {
            Log.e(LOG_TAG, "Invalid entry amount.")
            WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_invalid_amount))
            return false
        }

        // 0, a sum below zero or an amount that cannot be read is not booked. An unread
        // notification opened for manual entry starts at 0, and a pick that keeps the amount
        // let it be booked as a 0 entry, which closed the queue row.
        val amount = this.amountValue
        if (amount.isNaN() || amount.isInfinite() || amount <= 0.0) {
            Log.e(LOG_TAG, "Invalid entry amount.")
            WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_invalid_amount))
            return false
        }

        if (!this.leftAccountListAdapter.isSelected) {
            Log.e(LOG_TAG, "left side account is not selected!!!")
            WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_invalid_left_accounts))
            return false
        }

        if (!this.rightAccountListAdapter.isSelected) {
            Log.e(LOG_TAG, "right side account is not selected!!!")
            WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_invalid_right_accounts))
            return false
        }
        return true
    }

    /** The parts of [clearForms] that are safe before the account lists exist. */
    private fun resetForReviewPrefill() {
        binding.insertEntryTitle.setText("")
        binding.insertMemo.setText("")
        this.setAmount(0.0)
        this.datePicker.setDate(Calendar.getInstance().timeInMillis)
        this.selected = null
        binding.insertCategoryLeftTitle.text = this.resources.getString(R.string.insert_left_accounts)
        binding.insertCategoryRightTitle.text = this.resources.getString(R.string.insert_right_accounts)
        if (::leftAccountListAdapter.isInitialized) this.leftAccountListAdapter.clearSelection()
        if (::rightAccountListAdapter.isInitialized) this.rightAccountListAdapter.clearSelection()
        pendingLeftAccountId = null
        pendingRightAccountId = null
    }

    private fun clearForms() {
        binding.insertEntryTitle.setText("")
        binding.insertMemo.setText("")
        this.setAmount(0.0)
        this.datePicker.setDate(Calendar.getInstance().timeInMillis)
        this.selected = null

        binding.insertCategoryLeftTitle.text = this.resources.getString(R.string.insert_left_accounts)
        binding.insertCategoryRightTitle.text = this.resources.getString(R.string.insert_right_accounts)
        this.leftAccountListAdapter.clearSelection()
        this.rightAccountListAdapter.clearSelection()
        // pending-id fields would normally already be null via closeReviewSessionOnSuccess
        // but reset here too so a clearForms reached from any path leaves no stale prefill
        // that the next account-reload could re-stamp into the form.
        pendingLeftAccountId = null
        pendingRightAccountId = null
        // A cleared form is no longer the notification it was opened for: a session left
        // open was closed by the next, unrelated entry, and learned from it.
        endReviewSession()

        if (CurrentToolMode.EDITING == this.toolMode) {
            this.editingItem = null
        }
        this.toolMode = CurrentToolMode.INSERT
        this.setSubmitButton(this.toolMode)
    }

    private fun resetLatestItems(items : ArrayList<Item>) {
        this.adapterLatestItems.clear()
        this.adapterLatestItems.addAll(items)
        this.adapterLatestItems.notifyDataSetChanged()
    }

    override fun handleMessage(msg: Message) {

        val command = msg.what
        val booleanStatus = msg.arg1 == 1
        val obj = msg.obj

        // if fragment is added or not to the activity
        if (!this.isAdded) {
            return
        }

        when (command) {

            CommandID.WIMPLE_LOGGIN_SUCCESS ->
                //case CommandID.GET_ALL_SECTION_RECEIVED :
            {
                this.initWimple()
            }

            CommandID.GET_ALL_ACCOUNT_RECEIVED -> {

                binding.tiUpdateNotification.visibility = View.GONE
                if (!booleanStatus) {
                    return
                }

                val accountList = arrayListOf<Account>()
                if (obj is Collection<*>) {
                    for (given_item in obj) {
                        //if (given_item is Account) {
                            accountList.add(given_item as Account)
                        //}
                    }
                }

                if (accountList.isEmpty()) {
                    return
                }

                // The lists are rebuilt (a date change filters the accounts by date, and every
                // return to the screen reloads them); what is selected now is selected again
                // afterwards, when still listed. It comes before the latest item's accounts:
                // the user may have changed an account by hand after picking the item.
                val pickedLeft = leftAccountListAdapter.takeIf { it.isSelected }?.selected?.id
                val pickedRight = rightAccountListAdapter.takeIf { it.isSelected }?.selected?.id

                val assets = ArrayList<Account>()
                val liabilities = ArrayList<Account>()
                val capital = ArrayList<Account>()
                val income = ArrayList<Account>()
                val expenses = ArrayList<Account>()

                for (item in accountList) {

                    if (0 == item.type.compareTo("group"))
                        continue

                    when (item.what.firstOrNull()) {
                        'a'    // assets
                        -> assets.add(item)
                        'l'    // liabilities
                        -> liabilities.add(item)
                        'c'    // capital
                        -> capital.add(item)
                        'i'    // income
                        -> income.add(item)
                        'e'    // expenses
                        -> expenses.add(item)
                        else -> Log.e(LOG_TAG, "Invalid account item !!!!")
                    }
                }

                this.run {
                    val lHeader = ArrayList<String>()
                    lHeader.add(this.resources.getString(R.string.entry_header_asset_p))
                    lHeader.add(this.resources.getString(R.string.entry_header_debt_m))
                    lHeader.add(this.resources.getString(R.string.entry_header_capital_m))
                    lHeader.add(this.resources.getString(R.string.entry_header_expenses))

                    val lChild = HashMap<String, List<Account>>()
                    lChild[lHeader[0]] = assets
                    lChild[lHeader[1]] = liabilities
                    lChild[lHeader[2]] = capital
                    lChild[lHeader[3]] = expenses

                    this.leftAccountListAdapter.clear()
                    this.leftAccountListAdapter.setData(lHeader, lChild)
                    this.leftAccountListAdapter.notifyDataSetChanged()


                    for (idx in 0 until this.leftAccountListAdapter.groupCount)
                        binding.insertCategoryLeft.expandGroup(idx)

                    val selectedID = pickedLeft ?: this.selected?.leftAccountID?.takeIf { it.isNotEmpty() }
                    if (selectedID != null && !this.selectLeftCategory(selectedID)) {
                        binding.insertCategoryLeftTitle.text = this.resources.getString(R.string.insert_left_accounts)
                    }
                }

                this.run {
                    val rHeader = ArrayList<String>()
                    rHeader.add(this.resources.getString(R.string.entry_header_asset_m))
                    rHeader.add(this.resources.getString(R.string.entry_header_debt_p))
                    rHeader.add(this.resources.getString(R.string.entry_header_capital_p))
                    rHeader.add(this.resources.getString(R.string.entry_header_income))

                    val rChild = HashMap<String, List<Account>>()
                    rChild[rHeader[0]] = assets
                    rChild[rHeader[1]] = liabilities
                    rChild[rHeader[2]] = capital
                    rChild[rHeader[3]] = income

                    this.rightAccountListAdapter.clear()
                    this.rightAccountListAdapter.setData(rHeader, rChild)
                    this.rightAccountListAdapter.notifyDataSetChanged()

                    for (idx in 0 until this.rightAccountListAdapter.groupCount)
                        binding.insertCategoryRight.expandGroup(idx)

                    val selectedID = pickedRight ?: this.selected?.rightAccountID?.takeIf { it.isNotEmpty() }
                    if (selectedID != null && !this.selectRightCategory(selectedID)) {
                        binding.insertCategoryRightTitle.text = this.resources.getString(R.string.insert_right_accounts)
                    }

                    // Apply any review-queue prefill that was waiting for the adapters to
                    // hydrate. Idempotent — clears its own pending fields on success.
                    tryApplyPendingAccountSelection()
                }
            }

            CommandID.GET_FREQUENT_ITEMS_RESPONSE_RECEIVED, CommandID.GET_LATEST_ENTRY_RESPONSE_RECEIVED -> {
                // do nothing
            }

            CommandID.GET_LATEST_ITEMS_RESPONSE_RECEIVED -> {
                binding.tiUpdateNotification.visibility = View.GONE

                if (booleanStatus) {
                    this.latestItems = obj as ArrayList<Item>
                    Collections.sort(latestItems, Item.DateDescCompare())
                    resetLatestItems(this.latestItems)
                    filterLatestItems(binding.insertEntryTitle.text)
                }
            }

            CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED -> {
                val entryDate = obj as String

                binding.tiUpdateNotification.visibility = View.GONE

                Log.e(LOG_TAG, "GET_MAKE_ENTRY_RESPONSE_RECEIVED entryDate=$entryDate")
                if (booleanStatus) {
                    // Must run BEFORE clearForms — it reads the user-confirmed account
                    // selection (which may differ from the AI suggestion) and clears the
                    // review-session ids; clearForms then drops the form widgets' state.
                    closeReviewSessionOnSuccess()
                    WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.insert_success))
                    // A notification opened while this one was being sent is in the form now.
                    if (!prefilledSinceSubmit) this.clearForms()
                    this.wimple.getLatestItems(true)
                    this.wimple.getMonthlyItems(true)
                } else if (msg.arg2 == WimpleListenerBinder.MAKE_ENTRY_UNKNOWN) {
                    // Whooing may have stored it: saying "failed" invites a second, duplicate
                    // entry. The form is kept, so nothing typed is lost if it wasn't stored.
                    submittedReview = null
                    submittedBeforeRebuild = null
                    WimpleActivity.sm(CommandID.TOAST_LONG, this.resources.getString(R.string.insert_unknown))
                    this.wimple.getLatestItems(true)
                } else {
                    submittedReview = null
                    submittedBeforeRebuild = null
                    WimpleActivity.sm(CommandID.TOAST_LONG, this.resources.getString(R.string.insert_failed))
                }

                binding.btnSubmit.isEnabled = true
            }

            CommandID.MODIFY_ENTRY -> {

                if (null == obj || obj !is Item)
                    return

                // Editing an entry is no review: the queue row must not be closed by it.
                endReviewSession()
                this.toolMode = CurrentToolMode.EDITING
                this.setSubmitButton(this.toolMode)

                this.editingItem = obj
                this.setEntry(obj)

                WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.entry_modify_notice))
            }

            CommandID.ADD_MONTHLY_ITEM -> {

                if (null == obj || obj !is Item)
                    return

                endReviewSession()
                this.toolMode = CurrentToolMode.MONTHLY_INSERT
                this.setSubmitButton(this.toolMode)

                this.editingItem = obj
                this.setEntry(obj)

                WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.month_item_modify_notice))
            }

            CommandID.GET_MODIFY_ENTRY_RESPONSE_RECEIVED -> {

                binding.tiUpdateNotification.visibility = View.GONE

                if (booleanStatus) {
                    WimpleActivity.sm(CommandID.TOAST_SHORT, this.resources.getString(R.string.modify_success))
                    this.clearForms()
                } else {
                    WimpleActivity.sm(CommandID.TOAST_LONG, this.resources.getString(R.string.modify_failed))
                }
                binding.btnSubmit.isEnabled = true
            }
        }
    }

    /** An entry of the list is in the form, to be changed. */
    internal val isEditing: Boolean get() = toolMode == CurrentToolMode.EDITING

    internal val submitButton: View? get() = _binding?.btnSubmit

    /** A notification is in the form that is not on its way to Whooing. */
    internal val holdsUnsentReview: Boolean
        get() = activeReviewItemId != null && _binding?.btnSubmit?.isEnabled == true

    /**
     * A new entry was begun and is worth keeping when the form is left. Not one that is on its
     * way to Whooing: brought back after it was stored, it would be booked twice.
     */
    internal val hasDraft: Boolean
        get() {
            val binding = _binding ?: return false
            if (toolMode != CurrentToolMode.INSERT || activeReviewItemId != null || !binding.btnSubmit.isEnabled) return false
            return binding.insertEntryTitle.text.isNotBlank() || binding.insertMemo.text.isNotBlank() ||
                binding.insertAmount.text.toString().let { it.isNotBlank() && it != "0" } ||
                leftAccountListAdapter.isSelected || rightAccountListAdapter.isSelected ||
                pendingLeftAccountId != null || pendingRightAccountId != null
        }

    private fun setSubmitButton(mode: CurrentToolMode) {

        (activity as? WimpleActivity)?.refreshTitle()

        when (mode) {

            CurrentToolMode.INSERT -> {
                binding.btnSubmit.text = this.resources.getString(R.string.mode_entry_insert)
                binding.btnSubmit.backgroundTintList = androidx.core.content.ContextCompat.getColorStateList(requireContext(), R.color.md_theme_primary)
                binding.btnSubmit.setTextColor(androidx.core.content.ContextCompat.getColor(requireContext(), R.color.md_theme_on_primary))
            }

            CurrentToolMode.EDITING -> {
                binding.btnSubmit.text = this.resources.getString(R.string.mode_entry_modify)
                binding.btnSubmit.backgroundTintList = androidx.core.content.ContextCompat.getColorStateList(requireContext(), R.color.md_theme_secondary)
                binding.btnSubmit.setTextColor(androidx.core.content.ContextCompat.getColor(requireContext(), R.color.md_theme_on_secondary))
            }

            CurrentToolMode.MONTHLY_INSERT -> {
                binding.btnSubmit.text = this.resources.getString(R.string.mode_monthly_insert)
                binding.btnSubmit.backgroundTintList = androidx.core.content.ContextCompat.getColorStateList(requireContext(), R.color.md_theme_primary)
                binding.btnSubmit.setTextColor(androidx.core.content.ContextCompat.getColor(requireContext(), R.color.md_theme_on_primary))
            }
        }
    }

    /**
     * The floating button stands beside "거래 입력", not on top of it and of the account
     * list; "거래 입력" takes the whole width once the user has dragged the button away.
     */
    fun dockBesideFloatingButton() {
        val binding = _binding ?: return
        val beside = (activity as? WimpleActivity)?.hasFloatingButton != false &&
            !FloatingActionButtonController.isPlacedByUser(requireContext())
        val params = binding.btnSubmit.layoutParams as ViewGroup.MarginLayoutParams
        params.marginEnd = if (beside) resources.getDimensionPixelSize(R.dimen.fab_dock_width) else 0
        binding.btnSubmit.layoutParams = params
    }

    override fun setActivityInstance(instance: WimpleActivity) {
        //mainActivity = instance
    }

    companion object {

        private const val LOG_TAG = "TransactionInsertFrag"

        private const val STATE_TOOL_MODE = "form_mode"
        private const val STATE_EDITING_ID = "form_editing_id"
        private const val STATE_DATE = "form_date"
        private const val STATE_SUBMITTED = "form_submitted_review"
        private const val STATE_LEFT = "form_left"
        private const val STATE_RIGHT = "form_right"
        private const val STATE_PREFILLED = "form_prefilled"
        private const val STATE_REVIEW_ID = "form_review_id"
        private const val STATE_REVIEW_PARTNER = "form_review_partner"
        private const val STATE_REVIEW_MERCHANT = "form_review_merchant"
        private const val STATE_REVIEW_KIND = "form_review_kind"
        private const val STATE_REVIEW_TEXT = "form_review_text"
        private const val STATE_REVIEW_TITLE = "form_review_title"

        // Account.what values that mark the item-category column on each side
        // (left = 비용, right = 수익). Used by [shouldCascadeAccountSide] to
        // decide whether a frequent-item pick should overwrite a side mid-
        // review-session — the item-category column SHOULD follow, the
        // asset/liability/capital columns should NOT.
        private const val WHAT_LEFT_ITEM = "expenses"
        private const val WHAT_RIGHT_ITEM = "income"

        private val cal = Calculator()
        private var padRIDs: MutableList<Int> = arrayListOf()
    }
}
