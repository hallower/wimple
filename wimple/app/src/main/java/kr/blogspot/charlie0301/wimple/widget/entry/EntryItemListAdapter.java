package kr.blogspot.charlie0301.wimple.widget.entry;

import android.content.Context;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.model.Entry;
import kr.blogspot.charlie0301.wimple.model.Item;

public class EntryItemListAdapter extends BaseAdapter {

    private static final String LOG_TAG = "EntryItemListAdapter";
    private Context mContext;

    private List<Item> items = new ArrayList<>();

    /**
     * What the list shows of {@link #items}, as of the last notifyDataSetChanged(). With the
     * monthly items folded, one of them stands for all: its row is their heading alone.
     */
    private List<Item> shown = new ArrayList<>();
    private boolean monthlyFolded = false;
    private Runnable onMonthlyHeading = null;

    public EntryItemListAdapter(Context context) {
        mContext = context;
    }

    /** Takes effect with the next notifyDataSetChanged(). */
    public void setMonthlyFolded(boolean folded) {
        monthlyFolded = folded;
    }

    public boolean isMonthlyFolded() {
        return monthlyFolded;
    }

    /** A tap on the heading of the monthly items. */
    public void setOnMonthlyHeading(Runnable listener) {
        onMonthlyHeading = listener;
    }

    /** The row is the heading of the folded monthly items, and no item to open or delete. */
    public boolean isFoldedHeading(int position) {
        return monthlyFolded && !(shown.get(position) instanceof Entry);
    }

    @Override
    public void notifyDataSetChanged() {
        shown = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            // The last, nearest one: paging back starts from the day of the last row.
            boolean folded = monthlyFolded && !(item instanceof Entry)
                    && i + 1 < items.size() && !(items.get(i + 1) instanceof Entry);
            if (!folded) shown.add(item);
        }
        super.notifyDataSetChanged();
    }

    public void addItem(Item it) {

        if (items == null) {
            return;
        }

        //Log.e(LOG_TAG, "time=" + (new Date(it.getTime()).toString()) );

        int res = items.indexOf(it);
        if (res > -1) {
            items.remove(res);
            items.add(res, it);
        } else {
            items.add(it);
        }

        // Always resort, including the update-in-place branch above — skipping it there used
        // to rely on the list already being correctly ordered, which silently broke down
        // whenever this call landed between two out-of-order full sorts (e.g. a resume that
        // re-delivers already-known entries while newly-refreshed monthly items are still
        // mid-update). Re-sorting a modest list on every add is cheap and removes that whole
        // class of staleness.
        sortByDate();
    }


    public void removeEntry(String entryID) {

        for (int i = 0; i < items.size(); i++) {

            String itemDate = items.get(i).getDateValue();
            /*
			if(itemDate.startsWith("7")){
				Log.e(LOG_TAG, "MonthlyItem- date=" + items.get(i).getDateValue() + 
						", name=" + items.get(i).getItem() + " <> " + itemDate + " <>" + parsedEntryDate);
			}
			 */

            if (itemDate.startsWith("7") &&
                    0 == items.get(i).getId().compareTo(entryID)) {
                //Log.d(LOG_TAG, "Remove entry - id=" + items.get(i).getId() +
                //		", name=" + items.get(i).getItem());
                items.remove(i);
                return;
            }
        }
        Log.d(LOG_TAG, "Cante Remove entry - id=" + entryID);
    }

    public void removeItem(String itemID) {

        for (int i = 0; i < items.size(); i++) {

            String itemDate = items.get(i).getDateValue();

            if (itemDate.startsWith("9") &&
                    0 == items.get(i).getId().compareTo(itemID)) {
                //Log.d(LOG_TAG, "Remove item - id=" + items.get(i).getId() +
                //		", name=" + items.get(i).getItem());
                items.remove(i);
                return;
            }
        }
        Log.d(LOG_TAG, "Cante Remove item - id=" + itemID);
    }

    /*
     * because of no consistence between monthly item and newly added entry item,
     * just remove all same dated monthly items before all monthly item updating
     */
    public void removeSameDatedMonthlyItem(String entryDate) {

        String parsedEntryDate = entryDate;
        int pos = parsedEntryDate.indexOf(".");
        if (pos > 0) {
            parsedEntryDate = parsedEntryDate.substring(0, pos);
        }

        for (int i = 0; i < items.size(); i++) {

            String itemDate = items.get(i).getDateValue();
			/*
			if(itemDate.startsWith("9")){
				Log.e(LOG_TAG, "MonthlyItem- date=" + items.get(i).getDateValue() + 
						", name=" + items.get(i).getItem() + " <> " + itemDate + " <>" + parsedEntryDate);
			}
			 */

            if (itemDate.startsWith("9") &&
                    0 == itemDate.substring(1).compareTo(parsedEntryDate)) {
                //Log.d(LOG_TAG, "Remove Monthly Item - id=" + items.get(i).getId() +
                //		", name=" + items.get(i).getItem());
                items.remove(i);
                i -= 1;
                //return;
            }
        }
    }

    public void removeAllMonthlyItem() {

        for (int i = 0; i < items.size(); i++) {

            String itemDate = items.get(i).getDateValue();

            if (! (items.get(i) instanceof Entry)) {
                items.remove(i);
                i -= 1;
            }
        }
    }

    /** Everything the list holds, the folded items too. */
    public List<Item> getAllItems() {
        return new ArrayList<>(items);
    }

    public void setListItems(List<Item> lit) {
        items = lit;
    }

    public int getCount() {
        return shown.size();
    }

    public Object getItem(int position) {
        return shown.get(position);
    }

    /** Where the list shows an entry, -1 when it does not. */
    public int positionOf(String entryId) {
        for (int i = 0; i < shown.size(); i++) {
            if (shown.get(i) instanceof Entry && shown.get(i).getId().equals(entryId)) return i;
        }
        return -1;
    }

    public long getItemId(int position) {
        return position;
    }

    public View getView(int position, View convertView, ViewGroup parent) {

        Item item = shown.get(position);
        boolean hasHeading = startsGroup(position);

        EntryItemView itemView = (EntryItemView) convertView;
        if (null == itemView || !itemView.setData(item, hasHeading, isFoldedHeading(position))) {
            itemView = new EntryItemView(mContext);
            itemView.setData(item, hasHeading, isFoldedHeading(position));
        }
        if (hasHeading) bindHeading(itemView.getHeading(), position);
        return itemView;
    }

    /** Makes [view] the heading of the group the row belongs to. */
    public void bindHeading(TextView view, int position) {
        Item item = shown.get(position);
        boolean monthly = !(item instanceof Entry);
        long now = System.currentTimeMillis();
        String text = monthly ? monthlyHeading(now) : heading(mContext, item, now);
        if (!text.contentEquals(view.getText())) view.setText(text);

        // The heading of the monthly items folds and unfolds them, and is as tall as a button.
        int icon = !monthly ? 0 : monthlyFolded ? R.drawable.ic_expand_more : R.drawable.ic_expand_less;
        view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0);
        view.setMinimumHeight(monthly ? mContext.getResources().getDimensionPixelSize(R.dimen.list_heading_button) : 0);
        view.setOnClickListener(monthly ? v -> { if (onMonthlyHeading != null) onMonthlyHeading.run(); } : null);
        // Without a listener too: the tap must not open the entry under it.
        view.setClickable(true);
        ViewCompat.setStateDescription(view, !monthly ? null
                : mContext.getString(monthlyFolded ? R.string.list_monthly_folded : R.string.list_monthly_unfolded));
    }

    /** How many there are, and how many are due by today: folded, those would go unseen. */
    private String monthlyHeading(long now) {
        int count = 0;
        int due = 0;
        for (Item item : items) {
            if (item instanceof Entry) continue;
            count++;
            if (item.getDate() < now) due++;
        }
        return due == 0 ? mContext.getString(R.string.list_heading_monthly, count)
                : mContext.getString(R.string.list_heading_monthly_due, count, due);
    }

    /** Whether the row is the first of its group, the one that carries the heading. */
    public boolean startsGroup(int position) {
        return 0 == position || !groupOf(shown.get(position)).equals(groupOf(shown.get(position - 1)));
    }

    /** Rows of one group stand under one heading: an entry's day, or all monthly items. */
    private static String groupOf(Item item) {
        if (!(item instanceof Entry)) return "";
        // "7yyyyMMdd.sequence"
        String day = item.getDateValue();
        int dot = day.indexOf('.');
        return dot < 0 ? day : day.substring(0, dot);
    }

    private static String heading(Context context, Item item, long now) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(item.getDate());
        Calendar today = Calendar.getInstance();
        today.setTimeInMillis(now);
        Calendar yesterday = (Calendar) today.clone();
        yesterday.add(Calendar.DATE, -1);

        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        String fields = day.get(Calendar.YEAR) == today.get(Calendar.YEAR) ? "MMMdEEE" : "yMMMdEEE";
        String name = new SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, fields), locale).format(day.getTime());
        if (isSameDay(day, today)) return context.getString(R.string.list_heading_today, name);
        if (isSameDay(day, yesterday)) return context.getString(R.string.list_heading_yesterday, name);
        return name;
    }

    private static boolean isSameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    public void clean() {
        items.clear();
    }


    private void sortByDate() {
        Collections.sort(items, new MonthlyAwareDateCompare());
    }

    /**
     * Regular entries keep the existing newest-first order (dateValue descending), and always
     * sort entirely after every monthly item — this is a strict two-block grouping, not a
     * blended date sort, so monthly previews and recorded entries never interleave. Monthly
     * ("9"-prefixed dateValue) items are ordered among themselves by their real due-date
     * timestamp DESCENDING, so the furthest-future occurrence is at the top of the monthly
     * block and the nearest one (today, or still-unpaid and overdue) sits at the bottom,
     * immediately above where the real entries (newest-first) begin.
     *
     * This deliberately compares the full {@link Item#getDate()} timestamp rather than just
     * day-of-month: a monthly item's due date is already the server's resolved NEXT
     * occurrence (year + month + day) — e.g. once this month's charge is entered, the item's
     * date rolls forward to next month — so extracting day-of-month alone and reasoning about
     * "today ± wraparound" both threw away information the data already had AND actively
     * misread a same-day-number-next-month due date (e.g. 9/28 when today is 8/28) as due
     * today. A plain timestamp compare has no such ambiguity.
     */
    private static class MonthlyAwareDateCompare implements Comparator<Item> {
        @Override
        public int compare(Item lhs, Item rhs) {
            boolean lhsMonthly = lhs.getDateValue().startsWith("9");
            boolean rhsMonthly = rhs.getDateValue().startsWith("9");
            if (lhsMonthly != rhsMonthly) {
                return lhsMonthly ? -1 : 1;
            }
            if (!lhsMonthly) {
                return -1 * lhs.getDateValue().compareTo(rhs.getDateValue());
            }
            return Long.compare(rhs.getDate(), lhs.getDate());
        }
    }

}
