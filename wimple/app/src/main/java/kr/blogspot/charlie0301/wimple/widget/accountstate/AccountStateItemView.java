package kr.blogspot.charlie0301.wimple.widget.accountstate;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.widget.LinearLayout;
import android.widget.TextView;

import kr.blogspot.charlie0301.wimple.R;
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils;
import kr.blogspot.charlie0301.wimple.model.AccountState;
import kr.blogspot.charlie0301.wimple.widget.AccountChip;

public class AccountStateItemView extends LinearLayout {

    private final Context context;

    private LinearLayout llBackground = null;
    private TextView title = null;
    private TextView amount = null;

    public AccountStateItemView(Context context) {
        super(context);
        this.context = context;

        // Layout Inflation
        LayoutInflater inflater = (LayoutInflater) this.context
                .getSystemService(Context.LAYOUT_INFLATER_SERVICE);
        inflater.inflate(R.layout.list_account_state, this, true);

        llBackground = (LinearLayout) findViewById(R.id.as_background);
        title = (TextView) findViewById(R.id.as_item_title);
        amount = (TextView) findViewById(R.id.as_item_amount);
    }

    public AccountStateItemView(Context context, AccountState item) {
        this(context);
        setData(item);
    }


    public boolean setData(AccountState item) {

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

        return true;
    }

    public void clear() {
        title = null;
        amount = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        clear();
        super.onDetachedFromWindow();
    }

}
