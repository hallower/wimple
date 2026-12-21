package kr.blogspot.charlie0301.wimple.impl.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The keypad calculator of the amount field. Not an expression parser: every operator is
 * carried out as soon as the next one (or "=") is pressed, and the running total is shown.
 *
 * The number being typed is kept as text, exactly as it was keyed in, and the total as a
 * decimal number. Rebuilding the typed digits from a binary double is what used to turn
 * ten million into "1" and 0.0005 into something else as soon as it was used again.
 */
public class Calculator {

    public interface CalculatorResultListener {
        void OnResultUpdate(double amount);
    }

    private enum OPERATOR {NONE, PLUS, MIN, MUL, DIV}

    /** A double holds 15 digits exactly; more would be shown wrong, so more are not taken. */
    private static final int MAX_INTEGER_DIGITS = 15;
    /** What the amount field shows and what is sent to the server. */
    private static final int MAX_FRACTION_DIGITS = 4;
    private static final int DIVISION_SCALE = 10;

    private OPERATOR op = OPERATOR.NONE;
    private BigDecimal left = BigDecimal.ZERO;
    /** The number being typed: digits, at most one point, a leading minus after "=". */
    private final StringBuilder typed = new StringBuilder();
    private CalculatorResultListener listener;

    public Calculator() {
        listener = null;
    }

    private void init() {
        op = OPERATOR.NONE;
        left = BigDecimal.ZERO;
        typed.setLength(0);
    }

    private boolean isTyping() {
        return typed.length() > 0;
    }

    private BigDecimal typedValue() {
        String text = typed.toString();
        if (text.endsWith(".")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty() || text.equals("-")) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(text);
    }

    private Double show(BigDecimal value) {
        double shown = value.doubleValue();
        if (listener != null) {
            listener.OnResultUpdate(shown);
        }
        return shown;
    }

    private boolean hasRoomForADigit() {
        int point = typed.indexOf(".");
        if (point >= 0) {
            return typed.length() - point - 1 < MAX_FRACTION_DIGITS;
        }
        int digits = typed.length() - (typed.length() > 0 && typed.charAt(0) == '-' ? 1 : 0);
        return digits < MAX_INTEGER_DIGITS;
    }

    /** Appends [digit] [times] times, as far as there is room; a key too many is ignored. */
    private Double append(int digit, int times) {
        for (int i = 0; i < times && hasRoomForADigit(); i++) {
            typed.append((char) ('0' + digit));
        }
        return show(typedValue());
    }

    public Double shift(int value) {
        if (value < 0 || value > 9) {
            return show(typedValue());
        }
        return append(value, 1);
    }

    public Double zero(int len) {
        if (op == OPERATOR.NONE && !isTyping()) {
            left = BigDecimal.ZERO;
            return show(left);
        }
        return append(0, len);
    }

    public Double zero() {
        return zero(1);
    }

    public Double zeroTwice() {
        return zero(2);
    }

    /**
     * Carries out the waiting operator on the number typed. Nothing typed means nothing to
     * do: "1200 +" followed by another operator only changes the operator. A typed zero is
     * a number like any other.
     */
    private void calculate() {
        if (!isTyping()) {
            return;
        }
        BigDecimal right = typedValue();
        typed.setLength(0);

        switch (op) {
            case NONE:
                left = right;
                break;
            case PLUS:
                left = left.add(right);
                break;
            case MIN:
                left = left.subtract(right);
                break;
            case MUL:
                left = left.multiply(right);
                break;
            case DIV:
                // Dividing by zero leaves the amount as it is.
                if (right.signum() != 0) {
                    left = left.divide(right, DIVISION_SCALE, RoundingMode.HALF_UP);
                }
                break;
        }
        show(left);
    }

    private Double operator(OPERATOR next) {
        calculate();
        this.op = next;
        return left.doubleValue();
    }

    public Double plus() {
        return operator(OPERATOR.PLUS);
    }

    public Double minus() {
        return operator(OPERATOR.MIN);
    }

    public Double multiply() {
        return operator(OPERATOR.MUL);
    }

    public Double divide() {
        return operator(OPERATOR.DIV);
    }

    /**
     * Finishes the calculation. The result then is the number being typed: more digits
     * extend it and backspace shortens it, as before.
     */
    public Double eq() {
        calculate();
        this.op = OPERATOR.NONE;
        left = left.setScale(MAX_FRACTION_DIGITS, RoundingMode.HALF_UP);
        typed.setLength(0);
        if (left.signum() != 0) {
            typed.append(left.stripTrailingZeros().toPlainString());
        }
        return show(left);
    }

    public Double point() {
        if (typed.indexOf(".") >= 0) {
            return typedValue().doubleValue();
        }
        if (!isTyping()) {
            typed.append('0');
        }
        typed.append('.');
        return show(typedValue());
    }

    public Double clear() {
        init();
        return show(left);
    }

    public Double shiftBack() {
        if (!isTyping()) {
            return 0.0;
        }
        typed.setLength(typed.length() - 1);
        if (typed.length() > 0 && typed.charAt(typed.length() - 1) == '.') {
            typed.setLength(typed.length() - 1);
        }
        if (typed.length() == 1 && typed.charAt(0) == '-') {
            typed.setLength(0);
        }
        return show(typedValue());
    }

    /** Starts over from [value]: the next digit begins a new number, an operator uses it. */
    public Double setValue(Double value) {
        init();
        if (value != null && !value.isNaN() && !value.isInfinite()) {
            left = BigDecimal.valueOf(value);
        }
        return show(left);
    }

    /** The listener is told at once what the display shows now. */
    public void setListener(CalculatorResultListener listener) {
        this.listener = listener;
        show(isTyping() ? typedValue() : left);
    }
}
