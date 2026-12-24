package com.mystipixel.royalbazaar.market;

/** The price graphs a menu can show, each a row of {@code steps} bars. */
public enum PriceGraph {

    DAY("rbazaar_sparkline_24h", 24, 1),
    WEEK("rbazaar_sparkline_7d", 28, 6),
    MONTH("rbazaar_sparkline_30d", 30, 24);

    private final String placeholder;
    private final int steps;
    private final long stepMs;

    PriceGraph(String placeholder, int steps, int stepHours) {
        this.placeholder = placeholder;
        this.steps = steps;
        this.stepMs = stepHours * 60L * 60L * 1000L;
    }

    /** Without the percent signs. */
    public String placeholder() {
        return placeholder;
    }

    public int steps() {
        return steps;
    }

    public long stepMs() {
        return stepMs;
    }
}
