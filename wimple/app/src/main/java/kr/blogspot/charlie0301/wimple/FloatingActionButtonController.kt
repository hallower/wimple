package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.PreferenceManager
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Encapsulates all floating-action-button behavior previously living in [WimpleActivity]:
 *  - Per-fragment icon selection
 *  - Tap-to-rotate-fragment navigation
 *  - Drag-to-reposition with bounds clamping
 *  - Position persistence across launches
 *  - Computing the "next" and "one-after-next" pages based on user's floating-button preference
 *
 * The controller is deliberately decoupled from WimpleActivity's fragment-swap logic via two
 * callbacks: `onNavigateTo` fires when the user taps the FAB, and `currentMenuIdProvider` lets
 * this class read the hosting activity's current fragment id without coupling to it.
 *
 * Usage:
 *   val fabController = FloatingActionButtonController(
 *       activity, binding.fab,
 *       currentMenuIdProvider = { currentMenuID },
 *       onNavigateTo = { menuId -> replaceWimpleFragment(menuId) }
 *   )
 *   fabController.attach()
 *   // after a fragment swap from other sources (e.g. nav drawer):
 *   fabController.refreshIcon()
 */
class FloatingActionButtonController(
    private val activity: AppCompatActivity,
    private val fab: FloatingActionButton,
    private val currentMenuIdProvider: () -> Int,
    private val onNavigateTo: (menuId: Int) -> Unit,
    /** Whether two pages are one screen, as the entry form and the list on a large one. */
    private val isSameScreen: (Int, Int) -> Boolean,
    /** The button was put somewhere: by the app, or by the user at the end of a drag. */
    private val onPlaced: () -> Unit = {}
) {

    fun attach() {
        refreshIcon()
        fab.setOnClickListener { nextPage()?.let(onNavigateTo) }
        makeDraggable()
        // First-layout case: registering the listener before the activity's initial
        // layout pass guarantees parent dimensions are populated when restorePosition
        // reads them.
        runAfterNextLayout { restorePosition() }
    }

    /** Called by the hosting activity whenever the page changed: the icon shows the NEXT one.
     *  With nowhere to go the button gives way, still laid out so that it keeps its place. */
    fun refreshIcon() {
        val next = nextPage()
        fab.visibility = if (next == null) View.INVISIBLE else View.VISIBLE
        if (next != null) {
            setIconForMenu(next)
            fab.contentDescription = PageTitle.name(activity, next)
        }
        onPlaced()
    }

    /** False where the button gave way, see [refreshIcon]. */
    val isShown: Boolean get() = fab.visibility == View.VISIBLE

    private fun setIconForMenu(menuId: Int) {
        val iconRes = when (menuId) {
            R.id.menu_transaction_insert -> R.drawable.ic_page_insert
            R.id.menu_transaction_list -> R.drawable.ic_page_list
            R.id.menu_financial_overview -> R.drawable.ic_page_financial
            R.id.menu_saving -> R.drawable.ic_page_saving
            R.id.menu_debt -> R.drawable.ic_page_debt
            R.id.menu_income_expense_overview -> R.drawable.ic_page_income_expense
            R.id.menu_income -> R.drawable.ic_page_income
            R.id.menu_expense -> R.drawable.ic_page_expense
            else -> R.drawable.ic_page_insert
        }
        fab.setImageResource(iconRes)
    }

    /**
     * Where a press leads: the next of the pages chosen under 액션 버튼 지정, or the first of
     * them from a page that is not among them. By default from anywhere to the entry form,
     * and from there to the list. Null when none of them would change what is on screen.
     *
     * The preference holds menu ids behind a digit that gives their order
     * (`"3menu_financial_overview"`).
     */
    fun nextPage(): Int? {
        val current = currentMenuIdProvider()
        val pages = PreferenceManager.getDefaultSharedPreferences(activity.applicationContext)
            .getStringSet(SettingsFragment.KEY_FLOATING_BUTTON, null).orEmpty().sorted()
            .map { activity.resources.getIdentifier(it.substring(1), "id", activity.packageName) }
            .filter { it != 0 }
            .ifEmpty { listOf(R.id.menu_transaction_insert, R.id.menu_transaction_list) }
        val at = pages.indexOf(current)
        val inOrder = if (at < 0) pages else pages.drop(at + 1) + pages.take(at)
        return inOrder.firstOrNull { !isSameScreen(it, current) }
    }

    /**
     * Allowed range for the FAB's top-left corner, as [minX, minY, maxX, maxY], shrunk inward
     * from the raw parent bounds by system bars + system gesture + display cutout insets.
     *
     * Needed because targetSdk 35 forces edge-to-edge: the CoordinatorLayout now measures the
     * full display area, so clamping against raw parent width/height (the old behavior) lets
     * the FAB land flush against the physical screen edge. On large unfolded screens (Z Fold 7
     * main display) that edge strip is the system back-gesture zone, which steals the touch-down
     * before the FAB's OnTouchListener ever sees it — the button renders but can't be tapped,
     * exactly the "폴드 7에서 화면 테두리에 위치해서 사용을 못한다" report. Insetting the
     * draggable/save/restore range keeps the FAB out of that zone entirely, on any screen size.
     */
    private fun dragBounds(parent: ViewGroup): FloatArray {
        val insets = ViewCompat.getRootWindowInsets(fab)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.systemGestures() or
                WindowInsetsCompat.Type.displayCutout()
        )
        // The insets count from the window's edges. The parent may already end short of
        // them (the drawer layout keeps it off the system bars): only what still reaches
        // into it counts, or the button is held a whole navigation bar too high.
        val root = fab.rootView
        val at = IntArray(2).also { parent.getLocationInWindow(it) }
        val left = max(0, (insets?.left ?: 0) - at[0])
        val top = max(0, (insets?.top ?: 0) - at[1])
        val right = max(0, (insets?.right ?: 0) - (root.width - at[0] - parent.width))
        val bottom = max(0, (insets?.bottom ?: 0) - (root.height - at[1] - parent.height))

        val minX = left.toFloat()
        val minY = top.toFloat()
        // If insets are wider than the parent itself (e.g. a transient 0-size layout pass),
        // fall back to the un-inset bound rather than producing a negative-width range.
        val maxX = max(minX, (parent.width - right - fab.width).toFloat())
        val maxY = max(minY, (parent.height - bottom - fab.height).toFloat())
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    private fun makeDraggable() {
        var dX = 0f
        var dY = 0f
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false
        val dragThreshold = 8f

        fab.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Delta captures (touch point → view top-left) at press start, then the same
                    // delta is re-applied during MOVE. This makes the view follow the finger
                    // wherever it went, regardless of which point on the FAB the user grabbed.
                    dX = view.x - event.rawX
                    dY = view.y - event.rawY
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isDragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) {
                        val dx = abs(event.rawX - touchStartX)
                        val dy = abs(event.rawY - touchStartY)
                        if (dx > dragThreshold || dy > dragThreshold) isDragging = true
                    }
                    if (isDragging) {
                        val parent = view.parent as ViewGroup
                        val bounds = dragBounds(parent)
                        view.x = (event.rawX + dX).coerceIn(bounds[0], bounds[2])
                        view.y = (event.rawY + dY).coerceIn(bounds[1], bounds[3])
                    }
                    isDragging
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        savePosition(view.x, view.y)
                        // Consume the event so OnClickListener doesn't fire after a drag.
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    /**
     * Re-apply the persisted position against the current parent bounds. Called from
     * [WimpleActivity.onConfigurationChanged] so a fold/unfold (now handled live without
     * activity recreation, after configChanges was widened to cover screenLayout +
     * smallestScreenSize) still picks up the right per-state coordinates.
     *
     * Timing matters here. onConfigurationChanged fires BEFORE the framework has run a
     * new layout pass — observed via the system's `handleResized` log line landing a
     * few ms later, and the actual relayout tens of ms after that. So at this point:
     *
     *  - `parent.width` still reflects the OLD fold state (e.g. 1968px from unfolded
     *    when we're actually transitioning to the 1080px folded state).
     *  - The FAB's mLeft is still at the old gravity-end position.
     *  - androidx.core's doOnLayout short-circuits to "run immediately" because the
     *    view is already laid out and no layout has been requested yet — which means
     *    we'd compute translationX off the stale mLeft. The post-layout pass then
     *    updates mLeft to the new bounds without touching translationX, and the
     *    visible position lands far off-screen (left for fold, right for unfold).
     *
     * The fix: register an OnLayoutChangeListener and explicitly request a layout.
     * The listener fires *after* the next layout pass completes, by which time
     * `parent.width` and `mLeft` reflect the new config. Resetting translationX/Y
     * to 0 first prevents the FAB from briefly rendering at a wrong location during
     * the layout pass (gravity-end in the new bounds becomes the transient position
     * while we wait for restorePosition to run).
     */
    fun reapplyPosition() {
        fab.translationX = 0f
        fab.translationY = 0f
        runAfterNextLayout { restorePosition() }
        fab.requestLayout()
    }

    /**
     * Defer [action] until after the next layout pass completes. Unlike
     * `View.doOnLayout`, this never runs synchronously — even if the view is already
     * laid out, we wait for a fresh layout. That's the property we need around
     * config changes where parent bounds are about to update but haven't yet.
     *
     * It is the parent's pass that is waited for: the button may be laid out before the
     * page, whose corner [restorePosition] needs.
     */
    private inline fun runAfterNextLayout(crossinline action: () -> Unit) {
        val laidOut = fab.parent as? View ?: fab
        laidOut.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                laidOut.removeOnLayoutChangeListener(this)
                action()
            }
        })
    }

    /**
     * Persist the FAB position under a key pair scoped to the current fold state.
     * R.bool.isLargeScreen splits "compact" (phone / Z Fold cover) from "expanded"
     * (tablet / Z Fold main). Each state remembers where the user parked the FAB
     * on it independently — dragging on the cover doesn't move the unfolded
     * placement, and vice versa.
     *
     * The drag handler already clamps during MOVE, but we re-clamp at save time
     * as a defensive guard so a future change to the drag path can't accidentally
     * persist out-of-bounds coordinates that would later resolve off-screen.
     */
    private fun savePosition(x: Float, y: Float) {
        val parent = fab.parent as? ViewGroup
        val clampedX: Float
        val clampedY: Float
        if (parent != null && parent.width > 0 && parent.height > 0) {
            val bounds = dragBounds(parent)
            clampedX = x.coerceIn(bounds[0], bounds[2])
            clampedY = y.coerceIn(bounds[1], bounds[3])
        } else {
            clampedX = x
            clampedY = y
        }

        val (keyX, keyY) = positionKeysForCurrentConfig()
        PreferenceManager.getDefaultSharedPreferences(activity).edit()
            .putFloat(keyX, clampedX)
            .putFloat(keyY, clampedY)
            .apply()
        // Dropped in the corner: it goes to its own place there.
        if (parent != null && inHomeCorner(clampedX, clampedY, parent)) restorePosition() else onPlaced()
    }

    /**
     * The bottom right corner, where the entry form keeps room for the button beside
     * "거래 입력". A button parked there roughly stood on both of them.
     */
    private fun inHomeCorner(x: Float, y: Float, parent: ViewGroup): Boolean {
        val margin = activity.resources.getDimensionPixelSize(R.dimen.fab_margin)
        val (right, bottom) = pageCorner(parent)
        return x + fab.width / 2f > right - fab.width - 2 * margin &&
            y + fab.height > bottom - fab.height - margin
    }

    /**
     * The bottom right corner of the page. Not that of the parent, which on newer Android
     * goes on behind the navigation bar: the button stood on the bar's edge, with no margin
     * and lower than "거래 입력".
     */
    private fun pageCorner(parent: ViewGroup): Pair<Float, Float> {
        val page = parent.findViewById<View>(R.id.fragment_container)?.takeIf { it.width > 0 && it.height > 0 }
        return (page?.right ?: parent.width).toFloat() to (page?.bottom ?: parent.height).toFloat()
    }

    private fun restorePosition() {
        val parent = fab.parent as? ViewGroup ?: return
        val pw = parent.width.toFloat()
        val ph = parent.height.toFloat()
        if (pw <= 0f || ph <= 0f) return

        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        val (keyX, keyY) = positionKeysForCurrentConfig()

        // One-time migration from the pre-fold-aware single key pair. Whichever
        // fold state the user is in now inherits the legacy coordinates; the
        // other state stays unset until the user drags it (and meanwhile gets
        // the default bottom-end placement below).
        if (!prefs.contains(keyX) && prefs.contains(LEGACY_KEY_X)) {
            val legacyX = prefs.getFloat(LEGACY_KEY_X, 0f)
            val legacyY = prefs.getFloat(LEGACY_KEY_Y, 0f)
            prefs.edit()
                .putFloat(keyX, legacyX)
                .putFloat(keyY, legacyY)
                .remove(LEGACY_KEY_X)
                .remove(LEGACY_KEY_Y)
                .apply()
        }

        if (prefs.contains(keyX) && inHomeCorner(prefs.getFloat(keyX, 0f), prefs.getFloat(keyY, 0f), parent)) {
            prefs.edit().remove(keyX).remove(keyY).apply()
        }

        val bounds = dragBounds(parent)
        if (prefs.contains(keyX)) {
            val savedX = prefs.getFloat(keyX, 0f)
            val savedY = prefs.getFloat(keyY, 0f)
            fab.x = savedX.coerceIn(bounds[0], bounds[2])
            fab.y = savedY.coerceIn(bounds[1], bounds[3])
        } else {
            // No saved coords for this fold state. Reset to the layout's intent —
            // bottom-end with fab_margin — since the FAB has a manual x/y carried
            // over from the OTHER state and would otherwise sit at coordinates
            // that were correct for those bounds but are now off-screen or in
            // the middle of the smaller layout. Also kept clear of system bar /
            // gesture / cutout insets, so the default spot is never inside the
            // edge back-gesture zone on large edge-to-edge screens.
            val margin = activity.resources.getDimensionPixelSize(R.dimen.fab_margin).toFloat()
            val (right, bottom) = pageCorner(parent)
            fab.x = min(bounds[2], right - fab.width - margin).coerceAtLeast(bounds[0])
            fab.y = min(bounds[3], bottom - fab.height - margin).coerceAtLeast(bounds[1])
        }
        onPlaced()
    }

    private fun positionKeysForCurrentConfig() = positionKeys(activity)

    companion object {
        private fun positionKeys(context: Context): Pair<String, String> =
            if (context.resources.getBoolean(R.bool.isLargeScreen)) {
                KEY_FAB_POS_X_EXPANDED to KEY_FAB_POS_Y_EXPANDED
            } else {
                KEY_FAB_POS_X_COMPACT to KEY_FAB_POS_Y_COMPACT
            }

        /** True once the user has dragged the button on this kind of screen. */
        fun isPlacedByUser(context: Context): Boolean =
            PreferenceManager.getDefaultSharedPreferences(context).run {
                contains(positionKeys(context).first) || contains(LEGACY_KEY_X)
            }

        /**
         * The button used to walk through six pages, so what a press did depended on the
         * page. The settings screen had stored that default as if it were a choice.
         */
        fun replaceFormerDefault(context: Context) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            if (prefs.getBoolean(SettingsFragment.KEY_FLOATING_BUTTON_MOVED, false)) return
            val edit = prefs.edit().putBoolean(SettingsFragment.KEY_FLOATING_BUTTON_MOVED, true)
            if (prefs.getStringSet(SettingsFragment.KEY_FLOATING_BUTTON, null) == FORMER_DEFAULT) {
                val pages = context.resources.getStringArray(R.array.floating_button_default)
                edit.putStringSet(SettingsFragment.KEY_FLOATING_BUTTON, pages.toSet())
            }
            edit.apply()
        }

        private val FORMER_DEFAULT = setOf(
            "1menu_transaction_insert", "2menu_transaction_list", "4menu_saving",
            "5menu_debt", "7menu_income", "8menu_expense"
        )

        // Pre-fold-aware single key pair. Migrated once into whichever per-state
        // pair matches the active fold mode at first restore.
        private const val LEGACY_KEY_X = "fab_pos_x"
        private const val LEGACY_KEY_Y = "fab_pos_y"

        // Per-fold-state absolute pixel coordinates. The compact pair is used when
        // R.bool.isLargeScreen is false (Z Fold cover, phones); the expanded pair
        // when true (Z Fold main display, tablets).
        private const val KEY_FAB_POS_X_COMPACT = "fab_pos_x_compact"
        private const val KEY_FAB_POS_Y_COMPACT = "fab_pos_y_compact"
        private const val KEY_FAB_POS_X_EXPANDED = "fab_pos_x_expanded"
        private const val KEY_FAB_POS_Y_EXPANDED = "fab_pos_y_expanded"
    }
}
