package com.mystipixel.royalbazaar.market;

/** Draws prices over time as a row of block characters, lowest to highest. */
public final class Sparkline {

    private static final String BARS = "▁▂▃▄▅▆▇█";
    private static final int FLAT = 3;

    private Sparkline() {
    }

    /**
     * One character per price. A price of 0 means none was recorded: it repeats the one before, and is left out
     * at the start. Empty when there are fewer than two prices.
     */
    public static String of(double[] prices) {
        double low = Double.MAX_VALUE;
        double high = 0;
        int known = 0;
        for (double price : prices) {
            if (price > 0) {
                low = Math.min(low, price);
                high = Math.max(high, price);
                known++;
            }
        }
        if (known < 2) {
            return "";
        }
        // a move too small to show as a price change would otherwise fill the whole height
        boolean flat = high - low < high * 0.001;
        StringBuilder out = new StringBuilder(prices.length);
        int bar = -1;
        for (double price : prices) {
            if (price > 0) {
                bar = flat ? FLAT : (int) Math.round((price - low) / (high - low) * (BARS.length() - 1));
            }
            if (bar >= 0) {
                out.append(BARS.charAt(bar));
            }
        }
        return out.toString();
    }
}
