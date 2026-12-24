package com.mystipixel.royalbazaar.market;

/**
 * An item's pricing parameters, without its live price. Immutable, so the database thread can price
 * trades and reversion from it while the {@link MarketItem} itself stays on the main thread.
 *
 * @param link the item whose stored price this one shares, or null when it has its own
 * @param sellTax the part of a sale's worth that is taken out of the economy, from 0 up to but not including 1
 */
public record Curve(String id, double basePrice, double spread, double elasticity, double reversionRate,
                    double floor, double ceiling, double sellTax, Link link) {

    /** One of this item is worth {@code ratio} of item {@code id}, always. */
    public record Link(String id, double ratio) {
    }

    public Curve(String id, double basePrice, double spread, double elasticity, double reversionRate,
                 double floor, double ceiling) {
        this(id, basePrice, spread, elasticity, reversionRate, floor, ceiling, 0, null);
    }

    public double clamp(double mid) {
        return PricingEngine.clamp(mid, floor, ceiling);
    }

    /** The same curve priced at another spread; {@code this} when the spread is unchanged. */
    public Curve withSpread(double other) {
        return other == spread ? this : new Curve(id, basePrice, other, elasticity, reversionRate, floor, ceiling,
                sellTax, link);
    }

    /** The same curve with another sell tax; {@code this} when it is unchanged. */
    public Curve withSellTax(double other) {
        return other == sellTax ? this
                : new Curve(id, basePrice, spread, elasticity, reversionRate, floor, ceiling, other, link);
    }

    /** The same curve on another item's stored price. */
    Curve withLink(Link other) {
        return new Curve(id, basePrice, spread, elasticity, reversionRate, floor, ceiling, sellTax, other);
    }

    /** The {@code rb_state} row that holds the price: this item's own, or the one it is linked to. */
    public String stateId() {
        return link == null ? id : link.id();
    }

    /** This item's mid for a stored one. */
    public double fromStored(double mid) {
        return link == null ? mid : mid * link.ratio();
    }

    /** The mid to store for one of this item's. */
    public double toStored(double mid) {
        return link == null ? mid : mid / link.ratio();
    }

    public double startingMid() {
        return clamp(basePrice);
    }
}
