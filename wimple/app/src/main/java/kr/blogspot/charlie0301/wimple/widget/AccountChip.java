package kr.blogspot.charlie0301.wimple.widget;

import android.content.Context;
import android.content.res.ColorStateList;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import kr.blogspot.charlie0301.wimple.R;

/** The coloured name tag of an account: one colour per kind, the same on every screen. */
public final class AccountChip {

    private AccountChip() {
    }

    /** [kind]: an account category of Whooing ("assets", "liabilities", ...). */
    public static void style(TextView tv, String kind) {
        switch (kind == null || kind.isEmpty() ? ' ' : kind.charAt(0)) {
            case 'c': // capital
                paint(tv, R.color.md_theme_surface_container_high, R.color.md_theme_on_surface, true);
                break;
            case 'a': // assets
                paint(tv, R.color.md_theme_primary_container, R.color.md_theme_on_primary_container, true);
                break;
            case 'l': // liabilities (Red)
                paint(tv, R.color.md_theme_liabilities_container, R.color.md_theme_on_liabilities_container, true);
                break;
            case 'i': // income (Green)
                paint(tv, R.color.md_theme_success_container, R.color.md_theme_on_success_container, true);
                break;
            case 'e': // expenses (Yellow)
                paint(tv, R.color.md_theme_warning_container, R.color.md_theme_on_warning_container, true);
                break;
            default:
                paint(tv, R.color.md_theme_surface_variant, R.color.md_theme_on_surface_variant, false);
        }
    }

    /** A group of accounts. */
    public static void styleGroup(TextView tv) {
        paint(tv, R.color.md_theme_primary, R.color.md_theme_on_primary, false);
    }

    private static void paint(TextView tv, int background, int text, boolean soft) {
        Context context = tv.getContext();
        int color = ContextCompat.getColor(context, background);
        tv.setBackgroundResource(R.drawable.bg_chip);
        // The softening goes into the tint. It was set as the alpha of the background, which
        // the framework shares: other things in that colour, the status bar too, went pale.
        tv.setBackgroundTintList(ColorStateList.valueOf(soft ? ColorUtils.setAlphaComponent(color, 200) : color));
        tv.setTextColor(ContextCompat.getColor(context, text));
    }
}
