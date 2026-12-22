package kr.blogspot.charlie0301.wimple.widget.budgetstate;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.widget.LinearLayout;
import android.widget.TextView;

import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils;
import kr.blogspot.charlie0301.wimple.model.AccountState;
import kr.blogspot.charlie0301.wimple.model.Budget;
import kr.blogspot.charlie0301.wimple.widget.AccountChip;

public class BudgetStateItemView extends LinearLayout {

    private LinearLayout llBackground = null;
    private TextView budget = null;
    private TextView title = null;
    private TextView percentage = null;
    private TextView amount = null;

    public BudgetStateItemView(Context context) {
        super(context);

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

        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);

        if (item.getGroup()) {
            AccountChip.styleGroup(title);
            amount.setTypeface(null, Typeface.BOLD);
            layoutParams.setMargins(0, 0, 0, 0);
        } else {
            amount.setTypeface(null, Typeface.NORMAL);
            layoutParams.setMargins(30, 0, 0, 0);
        }
        llBackground.setLayoutParams(layoutParams);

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
