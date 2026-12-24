package com.mystipixel.royalbazaar.market;

/**
 * An item's pricing parameters, without its live price. Immutable, so the database thread can price
 * trades and reversion from it while the {@link MarketItem} itself stays on the main thread.
 *
 * @param sellTax the part of a sale's worth that is taken out of the economy, from 0 up to but not including 1
 */
public record Curve(String id, double basePrice, double spread, double elasticity, double reversionRate,
                    double floor, double ceiling, double sellTax) {

    public Curve(String id, double basePrice, double spread, double elasticity, double reversionRate,
                 double floor, double ceiling) {
        this(id, basePrice, spread, elasticity, reversionRate, floor, ceiling, 0);
    }

    public double clamp(double mid) {
        return PricingEngine.clamp(mid, floor, ceiling);
    }

    /** The same curve priced at another spread; {@code this} when the spread is unchanged. */
    public Curve withSpread(double other) {
        return other == spread ? this : new Curve(id, basePrice, other, elasticity, reversionRate, floor, ceiling,
                sellTax);
    }

    /** The same curve with another sell tax; {@code this} when it is unchanged. */
    public Curve withSellTax(double other) {
        return other == sellTax ? this
                : new Curve(id, basePrice, spread, elasticity, reversionRate, floor, ceiling, other);
    }

    public double startingMid() {
        return clamp(basePrice);
    }
}
