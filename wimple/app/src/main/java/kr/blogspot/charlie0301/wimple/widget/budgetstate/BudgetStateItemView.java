package kr.blogspot.charlie0301.wimple.widget.budgetstate;

import android.content.Context;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.widget.LinearLayout;
import android.widget.TextView;

import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils;
import kr.blogspot.charlie0301.wimple.model.AccountState;
import kr.blogspot.charlie0301.wimple.model.Budget;
import kr.blogspot.charlie0301.wimple.widget.AccountChip;

public class BudgetStateItemView extends LinearLayout {

    /** How far an account stands in from its group, in pixels. */
    private static final int ROW_INDENT = 30;
    /** The shares of the row's width in list_budget_state.xml. */
    private static final float TITLE_WEIGHT = 0.36f;
    private static final float AMOUNT_WEIGHT = 0.25f;

    private LinearLayout llBackground = null;
    private TextView budget = null;
    private TextView title = null;
    private TextView percentage = null;
    private TextView amount = null;

    public BudgetStateItemView(Context context) {
        this(context, (AttributeSet) null);
    }

    public BudgetStateItemView(Context context, AttributeSet attrs) {
        super(context, attrs);

        // Layout Inflation
        LayoutInflater inflater = (LayoutInflater) context
                .getSystemService(Context.LAYOUT_INFLATER_SERVICE);
        inflater.inflate(R.layout.list_budget_state, this, true);

        llBackground = (LinearLayout) findViewById(R.id.as_background);
        budget = (TextView) findViewById(R.id.as_item_budget);
        title = (TextView) findViewById(R.id.as_item_title);
        percentage = (TextView) findViewById(R.id.as_item_percentage);
        amount = (TextView) findViewById(R.id.as_item_amount);
    }

    public BudgetStateItemView(Context context, AccountState item, Budget budget) {
        this(context);
        setData(item, budget);
    }

    /** The titles over the columns: a row like the others, so that they stand in line. */
    public void showColumnTitles(int percentageTitle) {
        title.setText(R.string.column_account);
        amount.setText(R.string.column_amount);
        percentage.setText(percentageTitle);
        budget.setText(R.string.column_budget);
        title.setBackground(null);
        amount.setTypeface(null, Typeface.NORMAL);
        for (TextView column : new TextView[]{title, amount, percentage, budget}) {
            column.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_on_surface_variant));
            column.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE);
            column.setTextSize(12);
        }
        title.getLayoutParams().height = LayoutParams.WRAP_CONTENT;
        llBackground.setMinimumHeight(0);
        setLeftMargin(ROW_INDENT);
    }

    /** Without any budget the two columns about it held nothing but dashes. */
    public void showBudgetColumns(boolean shown) {
        percentage.setVisibility(shown ? VISIBLE : GONE);
        budget.setVisibility(shown ? VISIBLE : GONE);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) amount.getLayoutParams();
        params.weight = shown ? AMOUNT_WEIGHT : 1 - TITLE_WEIGHT;
        amount.setLayoutParams(params);
    }

    private void setLeftMargin(int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.setMargins(margin, 0, 0, 0);
        llBackground.setLayoutParams(params);
    }

    public boolean setData(AccountState item) {
        return setData(item, null);
    }

    public boolean setData(AccountState item, Budget budget) {

        if (null == title)
            return false;

        title.setText(item.getAccountName());
        amount.setText(DateFormatUtils.getDecimalFormat().format(item.getAmount()));
        amount.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_on_surface));
        AccountChip.style(title, item.getCategory());

        if (item.getGroup()) {
            AccountChip.styleGroup(title);
            amount.setTypeface(null, Typeface.BOLD);
            setLeftMargin(0);
        } else {
            amount.setTypeface(null, Typeface.NORMAL);
            setLeftMargin(ROW_INDENT);
        }

        amount.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_on_surface));
        percentage.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_on_surface));

        // A row is drawn into a view another row used before: one without a budget showed
        // that row's budget and share.
        if (null == budget) {
            this.budget.setText("");
            this.percentage.setText("");
            return true;
        }

        if (budget.getBudget() > 0) {

            if (item.getAmount() > budget.getBudget()) {
                if (item.getCategory().startsWith("in")) {
                    amount.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_primary));
                    percentage.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_primary));
                } else {
                    amount.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_error));
                    percentage.setTextColor(androidx.core.content.ContextCompat.getColor(getContext(), R.color.md_theme_error));
                }
            }

            this.budget.setText(DateFormatUtils.getDecimalFormat().format(budget.getBudget()));
            int pc = (int) ((item.getAmount() / budget.getBudget()) * 100);
            this.percentage.setText(String.valueOf(pc) + "%");
        } else {
            this.budget.setText(getContext().getResources().getString(R.string.budget_nothing_budget));
            this.percentage.setText(getContext().getResources().getString(R.string.budget_nothing_budget));
        }
        return true;
    }

    public void clear() {
        budget = null;
        title = null;
        amount = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        clear();
        super.onDetachedFromWindow();
    }

}
