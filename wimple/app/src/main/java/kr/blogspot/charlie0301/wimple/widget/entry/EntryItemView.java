package kr.blogspot.charlie0301.wimple.widget.entry;

import android.content.Context;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Calendar;
import java.util.Date;

import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.impl.WimpleImpl;
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils;
import kr.blogspot.charlie0301.wimple.model.Entry;
import kr.blogspot.charlie0301.wimple.model.Item;
import kr.blogspot.charlie0301.wimple.widget.AccountChip;

@SuppressWarnings("deprecation")
public class EntryItemView extends LinearLayout {

    private static final String LOG_TAG = "EntryItemView";
    private final Context context;

    private TextView date = null;
    private TextView title = null;
    private TextView memo = null;
    private TextView amount = null;
    private TextView total = null;
    private TextView left = null;
    private TextView right = null;
    private TextView heading = null;
    private View dateSpace = null;
    private View content = null;
    private View headingLine = null;

    public EntryItemView(Context context) {
        super(context);
        this.context = context;

        // Layout Inflation
        LayoutInflater inflater = (LayoutInflater) this.context
                .getSystemService(Context.LAYOUT_INFLATER_SERVICE);
        inflater.inflate(R.layout.list_entries, this, true);

        date = (TextView) findViewById(R.id.entry_item_date);
        title = (TextView) findViewById(R.id.entry_item_title);
        memo = (TextView) findViewById(R.id.entry_item_memo);
        amount = (TextView) findViewById(R.id.entry_item_amount);
        total = (TextView) findViewById(R.id.entry_item_total);
        left = (TextView) findViewById(R.id.entry_item_left);
        right = (TextView) findViewById(R.id.entry_item_right);
        heading = (TextView) findViewById(R.id.entry_item_heading);
        dateSpace = findViewById(R.id.entry_item_date_space);
        content = findViewById(R.id.entry_background);
        headingLine = findViewById(R.id.entry_item_heading_line);
    }

    /** What the rows from this one on have in common; filled in by the list. */
    public TextView getHeading() {
        return heading;
    }

    /** [hasHeading]: the row is the first of its group. [headingOnly]: the group is folded. */
    public boolean setData(Item item, boolean hasHeading, boolean headingOnly) {

        if (null == date)
            return false;

        heading.setVisibility(hasHeading ? View.VISIBLE : View.GONE);
        content.setVisibility(headingOnly ? View.GONE : View.VISIBLE);
        headingLine.setVisibility(headingOnly ? View.VISIBLE : View.GONE);

        // An entry has its day in the heading; monthly items come under one, each with its own.
        int dateShown = item instanceof Entry ? View.GONE : View.VISIBLE;
        date.setVisibility(dateShown);
        dateSpace.setVisibility(dateShown);
        date.setText(DateFormatUtils.getGUIDateFormat().format(new Date(item.getDate())));
        title.setText(item.getItem());
        amount.setText(DateFormatUtils.getDecimalFormat().format(item.getAmount()));

        memo.setVisibility(View.GONE);
        total.setText("");

        if (item instanceof Entry) {

            Entry entry = (Entry) item;

            if (entry.getMemo().isEmpty()) {
                memo.setVisibility(View.GONE);
            } else {
                memo.setText(entry.getMemo());
                memo.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_on_surface_variant));
                memo.setVisibility(View.VISIBLE);
            }
            total.setText(DateFormatUtils.getDecimalFormat().format(entry.getBalance()));

            title.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_on_surface));
            // Color the amount by transaction type: expense=red, income=green, transfer=blue
            String leftType = item.getLeftAccount();
            String rightType = item.getRightAccount();
            int amountColorRes;
            if (leftType.startsWith("e") || rightType.startsWith("e")) {
                amountColorRes = R.color.text_red;
            } else if (leftType.startsWith("i") || rightType.startsWith("i")) {
                amountColorRes = R.color.text_green;
            } else {
                amountColorRes = R.color.text_blue;
            }
            amount.setTextColor(androidx.core.content.ContextCompat.getColor(context, amountColorRes));
        } else {
            /*
			background.setBackgroundResource(R.drawable.gray_box);
			LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT);
			params.setMargins(Utils.getDPSize(3), Utils.getDPSize(3), Utils.getDPSize(3), Utils.getDPSize(3));
			background.setLayoutParams(params);
			*/
            if (item.getDate() < Calendar.getInstance().getTimeInMillis()) {
                date.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_error));
            } else {
                date.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_outline));
            }
            title.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_outline));
            amount.setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.md_theme_outline));

        }
		
		/*
		 * // assets
		 * // liabilities
		 * // capital
		 * // income
		 * // expenses
		 */
        left.setText(WimpleImpl.getInstance().getAccountName(item.getLeftAccountID()));
        AccountChip.style(left, item.getLeftAccount());
        right.setText(WimpleImpl.getInstance().getAccountName(item.getRightAccountID()));
        AccountChip.style(right, item.getRightAccount());

        return true;
    }

    public void clear() {
        date = null;
        title = null;
        memo = null;
        amount = null;
        total = null;
        left = null;
        right = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        clear();
        super.onDetachedFromWindow();
    }

}
