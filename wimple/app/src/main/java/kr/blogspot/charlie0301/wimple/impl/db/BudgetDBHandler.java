package kr.blogspot.charlie0301.wimple.impl.db;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

import kr.blogspot.charlie0301.wimple.model.Budget;

/**
 * The budgets last fetched, income and expense each in a table of its own.
 *
 * They used to share one table and were read back by a "type" of income or expense that
 * no row ever had (the column holds account or group): once anything was stored, the cache
 * answered every question with nothing. The two "summary" rows also overwrote each other.
 * The old table "budget" is left alone; nothing reads it any more.
 */
public class BudgetDBHandler {

    private static final String INCOME_TABLE = "budget_income";
    private static final String EXPENSE_TABLE = "budget_expense";

    private static final String createSchema = "CREATE TABLE IF NOT EXISTS %s(" +
            "accountid TEXT, " +
            "budget TEXT, " +
            "current TEXT, " +
            "remains TEXT, " +
            "type TEXT, " +
            "PRIMARY KEY (accountid)" +
            ") ";

    private final DatabaseHandler income;
    private final DatabaseHandler expense;

    public BudgetDBHandler(Context context) {
        super();
        income = new DatabaseHandler(context, String.format(createSchema, INCOME_TABLE), INCOME_TABLE);
        income.setColumns(Budget.columns);
        expense = new DatabaseHandler(context, String.format(createSchema, EXPENSE_TABLE), EXPENSE_TABLE);
        expense.setColumns(Budget.columns);
    }

    private DatabaseHandler table(boolean isIncome) {
        return isIncome ? income : expense;
    }

    public boolean hasData(boolean isIncome) {
        return table(isIncome).getCountAll() > 0;
    }

    public void clean() {
        income.deleteAll();
        expense.deleteAll();
    }

    /** Puts [data] in place of what was stored for this kind, in one step. */
    public boolean replace(boolean isIncome, Map<String, Budget> data) {
        Collection<Budget> rows = new ArrayList<>();
        if (data != null) {
            for (Budget budget : data.values()) {
                if (budget != null) {
                    rows.add(budget);
                }
            }
        }
        return table(isIncome).replaceAll(rows);
    }

    public Collection<Budget> getAllBudgets(boolean isIncome) {
        Collection<Budget> acts = new ArrayList<>();
        Collection<IDatabaseRecord> records = table(isIncome).getItems("1 = 1");

        for (IDatabaseRecord record : records) {
            Budget data = new Budget();

            if (!data.setValues(record.getValues())) {
                continue;
            }
            acts.add(data);
        }
        return acts;
    }
}
