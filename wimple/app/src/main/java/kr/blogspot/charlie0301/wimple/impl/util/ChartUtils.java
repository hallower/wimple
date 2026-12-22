package kr.blogspot.charlie0301.wimple.impl.util;

import android.content.Context;

import kr.blogspot.charlie0301.wimple.R;

import com.github.mikephil.charting.charts.PieChart;
import com.github.mikephil.charting.components.Legend;
import com.github.mikephil.charting.data.PieData;
import com.github.mikephil.charting.data.PieDataSet;
import com.github.mikephil.charting.data.PieEntry;
import com.github.mikephil.charting.utils.Utils;

import java.util.ArrayList;
import java.util.List;


public class ChartUtils {

    public static PieChart makeChart(Context context,
                                     double[] dataValues,
                                     String[] legendValues,
                                     double maxValue) {
        Utils.init(context);

        List<PieEntry> entries = slices(dataValues, legendValues, maxValue,
                context.getString(R.string.chart_other));

        int[] barColorValues = new int[Math.max(1, entries.size())];
        for (int i = 0; i < barColorValues.length; i++) {
            barColorValues[i] = WidgetItem.predefinedColors[i % 9];
        }

        PieDataSet dataSet = new PieDataSet(entries, "");
        dataSet.setSliceSpace(3);
        dataSet.setColors(barColorValues);
        dataSet.setValueTextSize(18f);
        PieData data = new PieData(dataSet);

        PieChart chart = new PieChart(context);


        Legend l = chart.getLegend();
        l.setWordWrapEnabled(true);
        l.setForm(Legend.LegendForm.CIRCLE);
        /*
		l.setFormSize(10f);
		l.setForm(Legend.LegendForm.CIRCLE);
		l.setPosition(Legend.LegendPosition.BELOW_CHART_LEFT);
		l.setTextSize(12f);
		l.setTextColor(Color.BLACK);
		l.setXEntrySpace(5f);
		l.setYEntrySpace(5f);
		*/

        // Its default is the sample text "Description Label".
        chart.getDescription().setEnabled(false);
        chart.setUsePercentValues(true);
        chart.setHoleRadius(40f);
        chart.setData(data);
        chart.invalidate();
        return chart;
    }

    /**
     * The slices of the pie. The pie shows each slice's share of what it holds, so nothing
     * may go missing from it: slices of a tenth of the largest or less, too small to read,
     * are drawn as one [otherLabel] slice when there are several of them (a single one
     * keeps its own name). They used to be left out, and every share on show came out
     * larger than it is. Nothing of zero or less can be a slice.
     */
    public static List<PieEntry> slices(double[] values, String[] labels, double maxValue, String otherLabel) {
        List<PieEntry> big = new ArrayList<>();
        List<PieEntry> small = new ArrayList<>();
        double smallSum = 0;
        for (int i = 0; i < values.length; i++) {
            double v = values[i];
            if (!(v > 0)) continue;
            PieEntry e = new PieEntry((float) v, labels[i]);
            if (v <= maxValue * 0.1) {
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