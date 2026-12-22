package kr.blogspot.charlie0301.wimple.impl.util;

import android.content.Context;
import android.graphics.Color;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import kr.blogspot.charlie0301.wimple.R;

import com.github.mikephil.charting.charts.PieChart;
import com.github.mikephil.charting.components.Legend;
import com.github.mikephil.charting.components.LegendEntry;
import com.github.mikephil.charting.data.PieData;
import com.github.mikephil.charting.data.PieDataSet;
import com.github.mikephil.charting.data.PieEntry;
import com.github.mikephil.charting.utils.Utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


public class ChartUtils {

    /** More slices than this cannot be told apart, nor their names read. */
    static final int MAX_NAMED_SLICES = 6;

    /** Percent. A smaller slice has no room for its share: it is in the legend only. */
    private static final float MIN_LABELLED_SHARE = 7f;

    private static final int DARK_INK = 0xFF191919;

    public static PieChart makeChart(Context context,
                                     double[] dataValues,
                                     String[] legendValues,
                                     double maxValue) {
        Utils.init(context);

        List<PieEntry> entries = slices(dataValues, legendValues, maxValue,
                context.getString(R.string.chart_other));

        int[] colors = sliceColors(context, entries);
        List<Integer> inks = new ArrayList<>();
        for (int color : colors) inks.add(inkOn(color));

        PieDataSet dataSet = new PieDataSet(entries, "");
        dataSet.setSliceSpace(2);
        dataSet.setColors(colors);
        dataSet.setValueTextSize(13f);
        dataSet.setValueTextColors(inks);
        // Names and shares are in the legend; a slice only carries a share it has room for.
        dataSet.setValueFormatter((value, entry, index, handler) ->
                value < MIN_LABELLED_SHARE ? "" : shareText(value));

        PieChart chart = new PieChart(context);
        int text = ContextCompat.getColor(context, R.color.md_theme_on_surface);

        double total = 0;
        for (PieEntry e : entries) total += e.getValue();
        LegendEntry[] legend = new LegendEntry[entries.size()];
        StringBuilder spoken = new StringBuilder();
        for (int i = 0; i < legend.length; i++) {
            PieEntry e = entries.get(i);
            String label = e.getLabel() + " " + shareText(100 * e.getValue() / total);
            legend[i] = new LegendEntry(label, Legend.LegendForm.CIRCLE, Float.NaN, Float.NaN, null, colors[i]);
            spoken.append(i == 0 ? "" : ", ").append(label);
        }
        chart.setContentDescription(spoken);

        Legend l = chart.getLegend();
        l.setCustom(legend);
        l.setWordWrapEnabled(true);
        l.setMaxSizePercent(0.9f);
        l.setHorizontalAlignment(Legend.LegendHorizontalAlignment.CENTER);
        l.setForm(Legend.LegendForm.CIRCLE);
        l.setTextSize(12f);
        l.setTextColor(text);
        l.setXEntrySpace(12f);
        l.setYEntrySpace(4f);

        // Its default is the sample text "Description Label".
        chart.getDescription().setEnabled(false);
        chart.setUsePercentValues(true);
        chart.setDrawEntryLabels(false);
        chart.setHoleRadius(55f);
        chart.setHoleColor(ContextCompat.getColor(context, R.color.md_theme_surface));
        chart.setTransparentCircleRadius(0f);
        chart.setData(new PieData(dataSet));
        chart.invalidate();
        return chart;
    }

    private static final int[] SLICE_COLORS = {R.color.chart_1, R.color.chart_2, R.color.chart_3,
            R.color.chart_4, R.color.chart_5, R.color.chart_6};

    /** The colours in their fixed order; the merged slice, and any past the sixth, neutral. */
    static int[] sliceColors(Context context, List<PieEntry> entries) {
        String other = context.getString(R.string.chart_other);
        int[] colors = new int[Math.max(1, entries.size())];
        for (int i = 0; i < colors.length; i++) {
            boolean merged = i == entries.size() - 1 && i > 0 && other.equals(entries.get(i).getLabel());
            colors[i] = ContextCompat.getColor(context,
                    merged || i >= SLICE_COLORS.length ? R.color.chart_other_slice : SLICE_COLORS[i]);
        }
        return colors;
    }

    /** Black or white, whichever reads better on [background]. */
    static int inkOn(int background) {
        return ColorUtils.calculateContrast(Color.WHITE, background)
                >= ColorUtils.calculateContrast(DARK_INK, background) ? Color.WHITE : DARK_INK;
    }

    /** A share for reading: "38%", and never "0%" for something that is there. */
    static String shareText(double percent) {
        return percent < 0.5 ? "<1%" : Math.round(percent) + "%";
    }

    /**
     * The slices of the pie. The pie shows each slice's share of what it holds, so nothing
     * may go missing from it: slices of a tenth of the largest or less, too small to read,
     * are drawn as one [otherLabel] slice when there are several of them (a single one
     * keeps its own name). They used to be left out, and every share on show came out
     * larger than it is. Nothing of zero or less can be a slice.
     *
     * At most [MAX_NAMED_SLICES] slices keep their name, the largest ones: many slices of
     * about the same size were all drawn, with their names on top of each other.
     */
    public static List<PieEntry> slices(double[] values, String[] labels, double maxValue, String otherLabel) {
        List<PieEntry> big = new ArrayList<>();
        List<PieEntry> small = new ArrayList<>();
        double smallSum = 0;
        List<Double> sizes = new ArrayList<>();
        for (double v : values) if (v > maxValue * 0.1) sizes.add(v);
        Collections.sort(sizes, Collections.reverseOrder());
        // The smallest amount that still gets a slice of its own; ties may not push the
        // count over the limit, so only so many of that amount are let through.
        double floor = sizes.size() > MAX_NAMED_SLICES ? sizes.get(MAX_NAMED_SLICES - 1) : 0;
        int atFloorLeft = 0;
        for (int i = 0; i < Math.min(sizes.size(), MAX_NAMED_SLICES); i++) if (sizes.get(i) == floor) atFloorLeft++;

        for (int i = 0; i < values.length; i++) {
            double v = values[i];
            if (!(v > 0)) continue;
            PieEntry e = new PieEntry((float) v, labels[i]);
            boolean tooMany = v < floor || (v == floor && floor > 0 && atFloorLeft-- <= 0);
            if (v <= maxValue * 0.1 || tooMany) {
                small.add(e);
                smallSum += v;
            } else {
                big.add(e);
            }
        }
        if (small.size() == 1) big.add(small.get(0));
        else if (small.size() > 1) big.add(new PieEntry((float) smallSum, otherLabel));
        return big;
    }

}