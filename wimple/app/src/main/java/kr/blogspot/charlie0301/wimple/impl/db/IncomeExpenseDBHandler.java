package kr.blogspot.charlie0301.wimple.impl.db;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collection;

import kr.blogspot.charlie0301.wimple.model.AccountState;

public class IncomeExpenseDBHandler {

    private static String tableName = "incomeandexpense";
    private static String createSchema = "CREATE TABLE IF NOT EXISTS " + tableName + "(" +

            "accountid TEXT, " +
            "accountname TEXT, " +
            "category TEXT, " +
            "amount TEXT, " +
            "seq TEXT, " +
            "group_ TEXT, " +

            "PRIMARY KEY (accountid)" +
            ") ";

    private static DatabaseHandler dbHandler = null;

    public IncomeExpenseDBHandler(Context context) {
        super();

        dbHandler = new DatabaseHandler(context, createSchema, tableName);
        dbHandler.setColumns(AccountState.columns);
    }

    public boolean insert(AccountState data) {
        if (data != null) {
            return dbHandler.addItem(data);
        }
        //dbHandler.showAll();
        return false;
    }

    public boolean hasData() {
        return dbHandler.getCountAll() > 0;
    }

    public void clean() {
        //dbHandler.delete("user_id", ee.getInstance().getProfileID());
        dbHandler.deleteAll();
    }

    /**
     * Puts [data] in place of everything stored, in one step. Clearing only when the count
     * changed kept a row the server no longer has whenever another took its place.
     */
    public boolean replaceAll(Collection<AccountState> data) {
        Collection<AccountState> rows = new ArrayList<>();
        if (data != null) {
            for (AccountState row : data) {
                if (row != null) {
                    rows.add(row);
                }
            }
        }
        return dbHandler.replaceAll(rows);
    }

    public boolean insert(Collection<AccountState> data) {

        if (data == null || data.isEmpty()) {
            return false;
        }

        // TODO : use TCL
        for (AccountState act : data) {

            if (act != null) {
                dbHandler.addItem(act);
            }
        }
        dbHandler.showAll();
        return true;
    }

	/*
    private Collection<AccountState> get(String where){
    	Collection<AccountState> acts = new ArrayList<AccountState>();
    	Collection<IDatabaseRecord> records = dbHandler.getItems(where);

    	Log.d(tableName, where);

    	for(IDatabaseRecord record : records){
    		AccountState data = new AccountState();

    		if(!data.setValues(record.getValues())){
    			continue;
    		}
    		acts.add(data);
    	}

    	dbHandler.showAll();
    	return acts;
    }
	 */

    public Collection<AccountState> getAllAccountStates() {
        Collection<AccountState> acts = new ArrayList<>();
        Collection<IDatabaseRecord> records = dbHandler.getItems();

        for (IDatabaseRecord record : records) {
            AccountState data = new AccountState();

            if (!data.setValues(record.getValues())) {
                continue;
            }
            acts.add(data);
        }

        //dbHandler.showAll();
        return acts;
    }


    public void print() {
        dbHandler.showAll();
    }

}
