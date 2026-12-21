package kr.blogspot.charlie0301.wimple.impl.util;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class CalculatorTest {

    private Calculator calculator;
    private List<Double> updates;

    @Before
    public void setUp() {
        calculator = new Calculator();
        updates = new ArrayList<>();
        calculator.setListener(updates::add);
    }

    @Test
    public void plusAndEquals_accumulatesOperands() {
        calculator.shift(1);
        calculator.shift(2);
        calculator.plus();
        calculator.shift(3);

        assertEquals(15.0, calculator.eq(), 0.0001);
        assertEquals(15.0, updates.get(updates.size() - 1), 0.0001);
    }

    @Test
    public void point_buildsFractionalNumber() {
        calculator.shift(1);
        calculator.point();
        calculator.shift(2);
        calculator.shift(5);

        assertEquals(1.25, updates.get(updates.size() - 1), 0.0001);
    }

    private void type(String keys) {
        for (char key : keys.toCharArray()) {
            switch (key) {
                case '+': calculator.plus(); break;
                case '-': calculator.minus(); break;
                case '*': calculator.multiply(); break;
                case '/': calculator.divide(); break;
                case '=': calculator.eq(); break;
                case '.': calculator.point(); break;
                case '<': calculator.shiftBack(); break;
                case 'Z': calculator.zeroTwice(); break;
                case '0': calculator.zero(); break;
                default: calculator.shift(key - '0');
            }
        }
    }

    private double shown() {
        return updates.get(updates.size() - 1);
    }

    /** A typed zero is an operand like any other; it used to be taken for "nothing typed". */
    @Test
    public void addingZero_keepsTheSum_onTheDisplayToo() {
        type("12ZZ+0=");

        assertEquals(120000.0, shown(), 0.0001);
    }

    @Test
    public void multiplyingByZero_isZero() {
        type("5*0=");

        assertEquals(0.0, shown(), 0.0001);
    }

    @Test
    public void dividingByZero_leavesTheAmountAlone() {
        type("5/0=");

        assertEquals(5.0, shown(), 0.0001);
    }

    /** Ten million and more used to collapse to its first digit as soon as it was used again. */
    @Test
    public void aResultOfTenMillion_canBeCalculatedWithFurther() {
        type("5ZZZ+5ZZZ=");
        assertEquals(10000000.0, shown(), 0.0001);

        type("+1=");

        assertEquals(10000001.0, shown(), 0.0001);
    }

    @Test
    public void aResultOfTenMillion_canBeEditedWithBackspace() {
        type("5ZZZ+5ZZZ=<");

        assertEquals(1000000.0, shown(), 0.0001);
    }

    @Test
    public void aSmallFraction_survivesBeingUsedAgain() {
        type("1/2Z0=");
        assertEquals(0.0005, shown(), 0.00000001);

        type("+1=");

        assertEquals(1.0005, shown(), 0.00000001);
    }

    @Test
    public void aSecondPoint_afterAResultWithAFraction_isIgnored() {
        type("1.5=.5");

        assertEquals(1.55, shown(), 0.0001);
    }

    /** More keys than the amount can hold are ignored; they used to crash or show "NaN". */
    @Test
    public void mashingTheKeys_neitherCrashesNorShowsNaN() {
        type("1234567890123456789ZZZ<<<.123456789ZZ<<");

        for (double update : updates) {
            assertEquals("never NaN or infinite: " + update, false, Double.isNaN(update) || Double.isInfinite(update));
        }
    }

    @Test
    public void aNegativeResult_canBeCalculatedWithFurther() {
        type("3-5=");
        assertEquals(-2.0, shown(), 0.0001);

        type("+7=");

        assertEquals(5.0, shown(), 0.0001);
    }

    @Test
    public void aSetAmount_isTheStartOfTheNextCalculation() {
        calculator.setValue(1200.0);

        type("+3Z=");

        assertEquals(1500.0, shown(), 0.0001);
    }

    @Test
    public void shiftBack_removesLastDigit() {
        calculator.shift(1);
        calculator.shift(2);
        calculator.shift(3);

        assertEquals(12.0, calculator.shiftBack(), 0.0001);
    }
}
