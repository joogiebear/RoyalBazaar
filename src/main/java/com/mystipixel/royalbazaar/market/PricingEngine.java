package com.mystipixel.royalbazaar.market;

/**
 * Stateless bazaar pricing on an AMM-style curve: buying {@code q} moves {@code mid' = mid · e^(q/E)},
 * selling moves it down. Cost is the integral along the curve, so round-trips never profit.
 */
public final class PricingEngine {

    // log distance from base under which reversion lands on base, about 0.01%
    static final double SNAP_TO_BASE = 1e-4;

    private PricingEngine() {
    }

    public static double buyPrice(MarketItem i) {
        return i.mid() * (1.0 + i.spread() / 2.0);
    }

    public static double sellPrice(MarketItem i) {
        return sellPrice(i.curve(), i.mid());
    }

    public static double buyPrice(Curve c, double mid) {
        return mid * (1.0 + c.spread() / 2.0);
    }

    public static double sellPrice(Curve c, double mid) {
        return mid * (1.0 - c.spread() / 2.0) * (1.0 - c.sellTax());
    }

    /**
     * The spread after a mayor's {@code modifier}: {@code spread × modifier}, never above {@code spread} and
     * never below {@code minSpread}, the spread the EcoShop guard was built for. A modifier of 1 or more, or
     * one that isn't a number, leaves {@code spread} exactly as it is.
     */
    public static double effectiveSpread(double spread, double minSpread, double modifier) {
        if (!(modifier < 1.0)) {
            return spread;
        }
        return Math.max(minSpread, Math.min(spread, spread * modifier));
    }

    /** Total cost to buy {@code q} units at the current mid, including the buy-side spread. */
    public static double buyCost(MarketItem i, long q) {
        return buyCost(i.curve(), i.mid(), q);
    }

    public static double buyCost(Curve c, double mid, long q) {
        double e = c.elasticity();
        double raw = e * mid * Math.expm1(q / e);          // E·mid·(e^(q/E) − 1)
        return raw * (1.0 + c.spread() / 2.0);
    }

    /** Total proceeds from selling {@code q} units at the current mid, less the sell-side spread and the sell tax. */
    public static double sellProceeds(MarketItem i, long q) {
        return sellProceeds(i.curve(), i.mid(), q);
    }

    public static double sellProceeds(Curve c, double mid, long q) {
        double e = c.elasticity();
        double raw = e * mid * -Math.expm1(-q / e);        // E·mid·(1 − e^(−q/E))
        return raw * (1.0 - c.spread() / 2.0) * (1.0 - c.sellTax());
    }

    public static double midAfterBuy(MarketItem i, long q) {
        return midAfterBuy(i.curve(), i.mid(), q);
    }

    public static double midAfterBuy(Curve c, double mid, long q) {
        return c.clamp(mid * Math.exp(q / c.elasticity()));
    }

    public static double midAfterSell(MarketItem i, long q) {
        return midAfterSell(i.curve(), i.mid(), q);
    }

    public static double midAfterSell(Curve c, double mid, long q) {
        return c.clamp(mid * Math.exp(-q / c.elasticity()));
    }

    /** Pull mid a fraction {@code reversionRate} of the way back toward base, in log-space. */
    public static double revert(MarketItem i) {
        return revert(i.curve(), i.mid());
    }

    public static double revert(Curve c, double mid) {
        if (mid <= 0 || c.basePrice() <= 0) {
            return c.basePrice();
        }
        double logMid = Math.log(mid);
        double logBase = Math.log(c.basePrice());
        // within 0.01% of base, land on it: the curve never quite gets there, and every step is a
        // database write that each server then reads back
        if (Math.abs(logBase - logMid) < SNAP_TO_BASE) {
            return c.clamp(c.basePrice());
        }
        double next = Math.exp(logMid + (logBase - logMid) * c.reversionRate());
        return c.clamp(next);
    }

    public static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
