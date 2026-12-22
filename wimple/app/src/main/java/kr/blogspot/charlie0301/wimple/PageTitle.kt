package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.IdRes
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** What the toolbar says about the page on screen: its name, and the days a report covers. */
object PageTitle {

    /** [editing]: the entry form holds an entry of the list, not a new one. */
    fun name(context: Context, @IdRes menuId: Int, editing: Boolean = false): String {
        // A large screen shows two pages at once, under the name the drawer has for both.
        val paired = context.resources.getBoolean(R.bool.isLargeScreen)
        return context.getString(
            when (menuId) {
                R.id.menu_transaction_insert ->
                    if (paired) R.string.drawer_menu_transaction
                    else if (editing) R.string.mode_entry_modify
                    else R.string.title_transaction_insert_fragment
                R.id.menu_transaction_list ->
                    if (paired) R.string.drawer_menu_transaction else R.string.title_transaction_list_fragment
                R.id.menu_financial_overview -> R.string.drawer_menu_financial_state
                R.id.menu_saving -> if (paired) R.string.drawer_menu_financial_state else R.string.title_saving
                R.id.menu_debt -> if (paired) R.string.drawer_menu_financial_state else R.string.title_debt
                R.id.menu_income_expense_overview -> R.string.drawer_menu_income_expense
                R.id.menu_income -> if (paired) R.string.drawer_menu_income_expense else R.string.title_income
                R.id.menu_expense -> if (paired) R.string.drawer_menu_income_expense else R.string.title_expense
                R.id.menu_preference -> R.string.drawer_menu_preference
                else -> R.string.app_name
            }
        )
    }

    /** Balances are those of [now]; income and expenses run from the 1st of the month to it. */
    fun period(context: Context, @IdRes menuId: Int, now: Long): String? = when (menuId) {
        R.id.menu_financial_overview, R.id.menu_saving, R.id.menu_debt ->
            context.getString(R.string.period_as_of, day(context, now))

        R.id.menu_income_expense_overview, R.id.menu_income, R.id.menu_expense -> {
            val today = Calendar.getInstance().apply { timeInMillis = now }
            if (today.get(Calendar.DATE) == 1) day(context, now)
            else {
                val first = (today.clone() as Calendar).apply { set(Calendar.DATE, 1) }
                context.getString(R.string.period_in_month, day(context, first.timeInMillis), today.get(Calendar.DATE))
            }
        }

        else -> null
    }

    private fun day(context: Context, time: Long): String {
        val locale: Locale = context.resources.configuration.locales[0]
        return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale).format(Date(time))
    }
}
