package kr.blogspot.charlie0301.wimple.widget.budgetstate;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import kr.blogspot.charlie0301.wimple.model.AccountState;
import kr.blogspot.charlie0301.wimple.model.Budget;

public class BudgetStateItemListAdapter extends BaseAdapter {

    //private static final String LOG_TAG = "BudgetStateItemListAdapter";
    private Context mContext;

    private List<AccountState> items = new ArrayList<>();
    private Map<String, Budget> budgets = new HashMap<>();

    public BudgetStateItemListAdapter(Context context) {
        mContext = context;
    }

    public void addAccountState(AccountState it) {

        if (items == null) {
            return;
        }

        //Log.e(LOG_TAG, "time=" + (new Date(it.getTime()).toString()) );

        int res = items.indexOf(it);
        if (res > -1) {
            items.remove(res);
            items.add(res, it);
            return;

        } else {
            items.add(it);
        }
        sort();
    }


    public void setBudgets(Map<String, Budget> budgets) {
        this.budgets = budgets;
    }

    /** Whether any account in the table has a budget. */
    public boolean hasBudgets() {
        if (budgets == null) return false;
        for (AccountState item : items) {
            Budget budget = budgets.get(item.getAccountID());
            if (budget != null && budget.getBudget() != null && budget.getBudget() > 0) return true;
        }
        return false;
    }

    public int getCount() {
        return items.size();
    }

    public Object getItem(int position) {
        return items.get(position);
    }

    public long getItemId(int position) {
        return position;
    }

    public View getView(int position, View convertView, ViewGroup parent) {

        AccountState accountState = items.get(position);

        Budget budget;

        try {
            budget = budgets.get(accountState.getAccountID());
        } catch (Exception e) {
            budget = null;
        }

        BudgetStateItemView row = (BudgetStateItemView) convertView;
        if (row == null || !row.setData(accountState, budget)) {
            row = new BudgetStateItemView(mContext, accountState, budget);
        }
        row.showBudgetColumns(hasBudgets());
        return row;
    }

    public void clean() {
        items.clear();
    }


    private void sort() {
        Collections.sort(items, new AccountState.DateAscCompare());
    }
}
