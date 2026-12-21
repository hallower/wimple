package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.graphics.Point
import android.os.Bundle
import android.os.Message
import androidx.preference.PreferenceManager
import android.util.Log
import android.view.*
import android.view.ContextMenu.ContextMenuInfo
import android.view.View.OnTouchListener
import android.widget.AbsListView
import android.widget.AbsListView.OnScrollListener
import android.widget.AdapterView.AdapterContextMenuInfo
import android.widget.FrameLayout
import android.widget.Toast
import kr.blogspot.charlie0301.wimple.databinding.FragmentTransactionListTabBinding
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.widget.ItemListView
import kr.blogspot.charlie0301.wimple.widget.entry.EntryItemListAdapter
import java.util.*
import java.util.concurrent.Semaphore

class TransactionListFragment : androidx.fragment.app.Fragment(), IWimpleFragment {
    private val wimple = WimpleImpl.getInstance()

    private var _binding: FragmentTransactionListTabBinding? = null
    private val binding get() = _binding!!

    private lateinit var entryAdapter: EntryItemListAdapter

    private var isAllOldActivityFetched = false

    private var maxHeight = 0
    private var touchBaseY = 0f
    private var isShowingFirstItem = false
    private var isSwipeDowned = false


    /**
     * Paging back in time. The next request starts at the last row shown: one answer holds
     * [PAGE_SIZE] rows at most, so a busy month takes several. Only when an answer brought
     * nothing older does the next one start further back, at [emptyDownTo]; that holds for as
     * long as [emptyBelow] is still the last row's day. A failed request moves nothing.
     */
    private var emptyBelow = ""
    private var emptyDownTo = ""
    private var emptyMonths = 0

    /** The older request that is out: the last row's day when asked, and the oldest day asked for. */
    private var olderAsked: Pair<String, String>? = null


    /**
     * onAttach() > onCreate() > onCreateView() > onActivityCreated() > onStart() > onResume()
     * onPause() > onStop() > onDestroyView() > onDestroy() > onDetach()
     */

    override fun onResume() {
        updateSettings()
        // TODO : what is better? below line is duplicated running when activity restarting and after log in.
        updateLatestItems(false)
        super.onResume()
    }

    private fun updateLatestItems(forceUpdateMonthlyItems: Boolean) {
        // TODO : what is best? performance
        Log.e(LOG_TAG, "Force Refresh!!!")
        requestLatestEntries()
        wimple.syncEntryCacheIfNeeded()

        if (monthlyDisplay) {
            wimple.getMonthlyItems(forceUpdateMonthlyItems)
        }
    }

    /**
     * Asks for the last month of entries and shows the "updating" banner only when a
     * response is actually coming: before the session is initialised, or while another
     * entry request runs, the request is refused and the banner would never go away.
     */
    private fun requestLatestEntries() {
        val requested = wimple.getAllEntries(DateFormatUtils.getCurrentDateString(), DateFormatUtils.getLastMonthDateString(0L), 0)
        setShowingNotification(show = requested, isLatest = true)
    }

    /**
     * Day ranges (newest date, oldest date) whose refresh was refused because another entry
     * request was running. Only one runs at a time, so a booking or a change that lands
     * while the list is loading would otherwise never show up.
     */
    private val deferredRefreshes = LinkedHashSet<Pair<String, String>>()
    private var deferredRetries = 0

    /** Refetches the entries of one day range now, or as soon as the running request is done. */
    private fun refreshRange(latest: String, oldest: String) {
        if (!wimple.getAllEntries(latest, oldest, 0)) deferredRefreshes.add(latest to oldest)
    }

    /** Runs one refresh that had to wait. Called when an entry request has been answered. */
    private fun runDeferredRefresh() {
        val next = deferredRefreshes.firstOrNull() ?: return
        if (wimple.getAllEntries(next.first, next.second, 0)) {
            deferredRefreshes.remove(next)
            deferredRetries = 0
            return
        }
        // The answer can reach this screen a moment before the request lets go of its turn.
        if (deferredRetries++ < DEFERRED_RETRY_LIMIT) {
            _binding?.root?.postDelayed({ if (isAdded && _binding != null) runDeferredRefresh() }, DEFERRED_RETRY_MS)
        } else {
            // Stays queued for the next answered request.
            deferredRetries = 0
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?,
                              savedInstanceState: Bundle?): View? {
        _binding = FragmentTransactionListTabBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val sessionParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        entryAdapter = EntryItemListAdapter(context)
        // A new, empty list: paging starts again from the newest month.
        isAllOldActivityFetched = false
        emptyBelow = ""
        emptyDownTo = ""
        emptyMonths = 0
        olderAsked = null

        binding.entryListView.setAdapter(entryAdapter)
        binding.entryListView.layoutParams = sessionParams

        registerForContextMenu(binding.entryListView)

        wimple.storedEntries

        binding.entryListView.setOnScrollListener(object : OnScrollListener {

            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) {}

            override fun onScroll(view: AbsListView, firstVisibleItem: Int,
                                  visibleItemCount: Int, totalItemCount: Int) {

                //Log.d(LOG_TAG, "firstVisible=" + firstVisibleItem + ", visibleItemCount=" + visibleItemCount + ", totalItemCount=" + totalItemCount);

                isShowingFirstItem = firstVisibleItem == 0

                val percentage = (firstVisibleItem.toFloat() + visibleItemCount.toFloat()) / totalItemCount.toFloat() * 100
                //Log.d(LOG_TAG, "Percentage=" + percentage + ", isAllOldActivityFetched=" + isAllOldActivityFetched + ", available permit=" + available.availablePermits());

                if (percentage >= 70) loadOlder()
            }
        })

        binding.entryListView.setOnDataSelectionListener { _, _, position, _ ->
            val item = entryAdapter.getItem(position) as Item
            if(item is Entry){
                WimpleActivity.sm(CommandID.MODIFY_ENTRY, item)
            }else{
                WimpleActivity.sm(CommandID.ADD_MONTHLY_ITEM, item)
            }
        }

        val wm = requireContext().getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = wm.defaultDisplay
        val size = Point()
        display.getSize(size)
        maxHeight = size.y

        binding.entryListView.setOnTouchListener(OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    //TOUCH STARTED
                    touchBaseY = event.y
                    isSwipeDowned = false
                    return@OnTouchListener false
                }
                MotionEvent.ACTION_MOVE -> {

                    val currentY = event.y
                    val sizeInY = (touchBaseY - currentY).toDouble()

                    // TODO : position check
                    if (sizeInY < 0 && isShowingFirstItem) {
                        if (Math.abs(sizeInY) > maxHeight.toDouble() * 0.17) {
                            isSwipeDowned = true
                        }
                    }
                    return@OnTouchListener false
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                    if (isSwipeDowned) {
                        isSwipeDowned = false
                        updateLatestItems(true)
                    }
                    return@OnTouchListener false
                }
            }


            false
        })
    }

    /** Asks for the month before the oldest one asked for, at the end of the list. */
    @androidx.annotation.VisibleForTesting
    internal fun loadOlder() {
        if (isAllOldActivityFetched || !available.tryAcquire()) return
        Log.d(LOG_TAG, "loading older entries")

        if (entryAdapter.count == 0) {
            val requested = wimple.getAllEntries(DateFormatUtils.getCurrentDateString(), DateFormatUtils.getLastMonthDateString(0L), 0)
            setShowingNotification(show = requested, isLatest = false)
            // No response will release the permit for a refused request.
            if (!requested) available.release()
            return
        }
        val lastDate = lastShownDay()
        if (lastDate != emptyBelow) {
            emptyBelow = lastDate
            emptyDownTo = ""
            emptyMonths = 0
        }
        // Months asked for in a row without one older row: the start of the ledger.
        if (emptyMonths >= MAX_EMPTY_MONTHS) {
            Log.d(LOG_TAG, "no older entries")
            isAllOldActivityFetched = true
            available.release()
            return
        }

        val from = emptyDownTo.ifEmpty { lastDate }
        val to = DateFormatUtils.getLastMonthDateString(from)
        val requested = wimple.getAllEntries(from, to, 0)
        setShowingNotification(show = requested, isLatest = false)
        if (requested) olderAsked = lastDate to to else available.release()
    }

    private fun lastShownDay(): String =
        DateFormatUtils.getServerDateString((entryAdapter.getItem(entryAdapter.count - 1) as Item).dateValue.drop(1))

    /** After the answer to [loadOlder] is in the list: did it bring anything older? */
    private fun noteOlderAnswer(answered: Boolean, rows: Int) {
        val (askedBelow, askedDownTo) = olderAsked ?: return
        olderAsked = null
        if (!answered || entryAdapter.count == 0 || lastShownDay() != askedBelow) return
        if (rows >= PAGE_SIZE) {
            // A full page of one day: the rest of the month is still to come.
            emptyDownTo = DateFormatUtils.getServerDateString(emptyDownTo.ifEmpty { askedBelow }, -1)
        } else {
            emptyDownTo = askedDownTo
            emptyMonths += 1
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // Clean up the binding reference to avoid memory leaks
        _binding = null
    }

    override fun handleMessage(msg: Message) {

        val command = msg.what
        val booleanStatus = msg.arg1 == 1
        val obj = msg.obj

        // if fragment is added or not to the activity
        if (!isAdded)
            return

        if (null == context)
            return

        when (command) {
            /*
		case  CommandID.CONNECTED :
		case  CommandID.UPDATE_FEEDS :

			//String sid = obj.toString();
			getFeeds();

			break;

		 */

            CommandID.WIMPLE_LOGGIN_SUCCESS, CommandID.GET_ALL_SECTION_RECEIVED -> {
                requestLatestEntries()
            }

            CommandID.GET_ENTRIES_RECEIVED -> {
                run {
                    setShowingNotification(show = false, isLatest = true)
                    try {
                        if (!booleanStatus) {
                            noteOlderAnswer(answered = msg.arg2 == WimpleListenerBinder.ENTRIES_NONE, rows = 0)
                            return
                        }

                        @Suppress("UNCHECKED_CAST") val list = obj as Collection<Entry>

                        for (item in list) {
                            entryAdapter.addItem(item)
                            //Log.d(LOG_TAG, "Entry adding - [" + item.getId() + "] " + item.getItem() + ", " + (new Date(item.getDate())).toString());
                        }
                        entryAdapter.notifyDataSetChanged()
                        noteOlderAnswer(answered = true, rows = list.size)
                    } finally {
                        // TODO : I cant' find how to solve this issue.
                        if (available.availablePermits() < 1)
                            available.release()
                        runDeferredRefresh()
                    }
                }
            }

            CommandID.GET_MAKE_ENTRY_RESPONSE_RECEIVED -> {
                run {
                    val entryDate = obj as String

                    refreshRange(DateFormatUtils.getServerDateString(entryDate), DateFormatUtils.getServerDateString(entryDate, -1))
                    // by date limit
                    //wimple.getAllEntries(DateFormatUtils.getCurrentDateString(), DateFormatUtils.getServerDateString(entryDate, -(int)(long)(monthlyDisplayAllowingDays)), 0);

                    if (monthlyDisplay) {
                        if (booleanStatus) {
                            entryAdapter.removeSameDatedMonthlyItem(entryDate)
                        }
                        wimple.getMonthlyItems(true)
                    }
                }
            }

            CommandID.GET_MODIFY_ENTRY_RESPONSE_RECEIVED -> {

                val entry = obj as Entry

                if (booleanStatus) {
                    entryAdapter.removeEntry(entry.id)
                    entryAdapter.notifyDataSetChanged()

                    var lastDate = entry.dateValue

                    if (lastDate.isNotEmpty())
                        lastDate = lastDate.substring(1)

                    refreshRange(DateFormatUtils.getServerDateString(lastDate), DateFormatUtils.getServerDateString(lastDate, -1))
                    // by date limit
                    //wimple.getAllEntries(DateFormatUtils.getCurrentDateString(), DateFormatUtils.getServerDateString(entryDate, -(int)(long)(monthlyDisplayAllowingDays)), 0);
                }
            }

            CommandID.GET_MONTHLY_ITEMS_RESPONSE_RECEIVED -> {

                if (!booleanStatus)
                    return

                if (!monthlyDisplay)
                    return

                entryAdapter.removeAllMonthlyItem()

                @Suppress("UNCHECKED_CAST") val list = obj as ArrayList<Item>
                // Nearest-to-now first (by real timestamp, not day-of-month), so due-soon and
                // recently-overdue items are kept preferentially over far-future ones when the
                // list has to be capped at monthlyDisplayItemsNumbers. Final on-screen order is
                // DESCENDING by the same real date (handled by EntryItemListAdapter's
                // MonthlyAwareDateCompare) — insertion order here doesn't need to match it,
                // since addItem() re-sorts the whole list on every call.
                val now = System.currentTimeMillis()
                val closestFirst = list.sortedBy { item -> kotlin.math.abs((item.date ?: 0L) - now) }

                val counts = if (monthlyDisplayItemsNumbers > closestFirst.size) closestFirst.size else monthlyDisplayItemsNumbers

                for (item in closestFirst.take(counts)) {
                    entryAdapter.addItem(item)
                    Log.d(LOG_TAG, "Adding Monthly item - ${item.id} - ${item.item} ${Date(item.date!!)}")
                }

                entryAdapter.notifyDataSetChanged()
            }

            CommandID.REMOVE_ENTRY_RESPONSE_RECEIVED -> {
                if (booleanStatus) {
                    WimpleActivity.sm(CommandID.TOAST_LONG, resources.getString(R.string.remove_entry_success))

                    // TODO : efficient
                    entryAdapter.removeEntry(obj as String)
                    entryAdapter.notifyDataSetChanged()
                    wimple.getMonthlyItems(true)
                } else {
                    WimpleActivity.sm(CommandID.TOAST_LONG, resources.getString(R.string.remove_entry_failed))
                }
            }

            CommandID.REMOVE_MONTHLY_ITEMS_RESPONSE_RECEIVED -> {
                if (booleanStatus) {
                    WimpleActivity.sm(CommandID.TOAST_LONG, resources.getString(R.string.remove_monthly_item_success))

                    // TODO : efficient
                    entryAdapter.removeItem(obj as String)
                    entryAdapter.notifyDataSetChanged()
                } else {
                    WimpleActivity.sm(CommandID.TOAST_LONG, resources.getString(R.string.remove_monthly_item_failed))
                }
            }
        }
    }

    override fun setActivityInstance(instance: WimpleActivity) {
        //mainActivity = instance;
    }

    fun setShowingNotification(show: Boolean, isLatest: Boolean) {

        if (null == _binding)
            return

        binding.entryListNotificationText.text = if (isLatest) {
            requireContext().resources.getString(R.string.update_latest_items)
        } else {
            requireContext().resources.getString(R.string.update_old_items)
        }

        binding.entryListNotification.visibility = if (show) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }


    override fun onCreateContextMenu(menu: ContextMenu, v: View, menuInfo: ContextMenuInfo?) {

        if (v.id == R.id.entry_list_view) {
            val lv = v as ItemListView
            val acmi = menuInfo as AdapterContextMenuInfo
            val item = lv.getItemAtPosition(acmi.position) as Item
            // The row pressed, kept as it is: the list can be refilled while the menu is open
            // (the server's answer, monthly items), and the position then names another row.
            contextItem = item

            menu.setHeaderTitle(item.item)

            menu.add(Menu.NONE, R.string.context_menu_delete_item, Menu.NONE, resources.getString(R.string.context_menu_delete_item))
        }
        //super.onCreateContextMenu(menu, v, menuInfo);
    }

    private var contextItem: Item? = null

    /** A deletion cannot be undone: it is asked once more, naming the row. */
    private fun confirmDelete(selectedItem: Item) {
        val ctx = context ?: return
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setMessage(getString(R.string.delete_entry_confirm, selectedItem.item))
            .setPositiveButton(R.string.context_menu_delete_item) { _, _ -> delete(selectedItem) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delete(selectedItem: Item) {
        Log.d(LOG_TAG, "removing item id=${selectedItem.id}")
        // 9 : item, 7 : entry
        if (selectedItem.dateValue.startsWith("9")) {
            wimple.removeMonthlyItem(selectedItem.id)
        } else {
            wimple.removeEntry(selectedItem.id)
        }
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.string.context_menu_delete_item -> {
                val selectedItem = contextItem
                    ?: (item.menuInfo as? AdapterContextMenuInfo)?.let { entryAdapter.getItem(it.position) as? Item }
                    ?: return true
                contextItem = null
                confirmDelete(selectedItem)
                return true
            }

            R.string.context_menu_one -> {
                Toast.makeText(context, resources.getString(R.string.context_menu_one), Toast.LENGTH_LONG).show()
                return true
            }
            else -> return super.onContextItemSelected(item)
        }
    }

    private fun updateSettings() {
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(requireContext())

        monthlyDisplay = sharedPref.getBoolean(SettingsFragment.KEY_MONTHLY_ITEM_DISPLAY, true)
        val pref = sharedPref.getString(SettingsFragment.KEY_MONTHLY_ITEM_COUNT, "5")
        monthlyDisplayItemsNumbers = Integer.parseInt(pref!!)
    }

    companion object {

        private const val LOG_TAG = "TransactionFragment"

        /** Empty months in a row, going back, before the list counts as complete. */
        private const val MAX_EMPTY_MONTHS = 6

        /** The most rows one answer holds; see EntryManager.getAllEntries. */
        private const val PAGE_SIZE = 40

        // Static reference

        private var monthlyDisplay = true
        private var monthlyDisplayItemsNumbers = 4
        private val available = Semaphore(1)
        private const val DEFERRED_RETRY_LIMIT = 5
        private const val DEFERRED_RETRY_MS = 200L
    }
}
