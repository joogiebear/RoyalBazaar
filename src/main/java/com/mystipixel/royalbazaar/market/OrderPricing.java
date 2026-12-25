package com.mystipixel.royalbazaar.market;

/**
 * How much of a buy or sell order fits between the current price and its limit. An order trades on the item's
 * plain curve, unit by unit, as long as the next unit costs no more (or pays no less) than the limit.
 */
public final class OrderPricing {

    // a limit typed as the exact price of one unit must not miss it over double noise
    private static final double SLACK = 1 + 1e-9;

    private OrderPricing() {
    }

    /** What the next unit costs. */
    public static double nextBuy(Curve curve, double mid) {
        return PricingEngine.buyCost(curve, mid, 1);
    }

    /** What the next unit pays. */
    public static double nextSell(Curve curve, double mid) {
        return PricingEngine.sellProceeds(curve, mid, 1);
    }

    /** How many units can be bought at {@code limit} or less each, at most {@code wanted}. */
    public static int buyable(Curve curve, double mid, double limit, int wanted) {
        return units(curve, limit * SLACK / nextBuy(curve, mid), wanted);
    }

    /** How many units can be sold at {@code limit} or more each, at most {@code wanted}. */
    public static int sellable(Curve curve, double mid, double limit, int wanted) {
        return units(curve, nextSell(curve, mid) * SLACK / limit, wanted);
    }

    // each unit is a factor e^(1/E) worse than the one before it, so k units fit while e^((k-1)/E) <= room
    private static int units(Curve curve, double room, int wanted) {
        if (!(room >= 1)) {
            return 0;
        }
        double fits = Math.floor(1 + curve.elasticity() * Math.log(room));
        return (int) Math.min(wanted, fits);
    }
}
