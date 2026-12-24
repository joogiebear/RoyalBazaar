package com.mystipixel.royalbazaar.market;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PricingEngineTest {

    private static final double BASE = 100.0;
    private static final double SPREAD = 0.06;      // 6%
    private static final double ELASTICITY = 1000;  // units to move price by a factor of e
    private static final double FLOOR = 10.0;
    private static final double CEILING = 1000.0;

    private static MarketItem item() {
        return new MarketItem("test:item", "cat", null, "", BASE, SPREAD, ELASTICITY, 0.10, FLOOR, CEILING,
                TradeMode.BOTH);
    }

    @Test
    void quotesStraddleMidBySpread() {
        MarketItem i = item();
        assertEquals(BASE * (1 + SPREAD / 2), PricingEngine.buyPrice(i), 1e-9);
        assertEquals(BASE * (1 - SPREAD / 2), PricingEngine.sellPrice(i), 1e-9);
        assertTrue(PricingEngine.buyPrice(i) > PricingEngine.sellPrice(i));
    }

    @Test
    void singleUnitCostApproximatesInstantQuote() {
        MarketItem i = item();
        // For q << E the integral collapses to the instantaneous price.
        assertEquals(PricingEngine.buyPrice(i), PricingEngine.buyCost(i, 1), PricingEngine.buyPrice(i) * 0.005);
        assertEquals(PricingEngine.sellPrice(i), PricingEngine.sellProceeds(i, 1), PricingEngine.sellPrice(i) * 0.005);
    }

    @Test
    void roundTripLosesMoney() {
        MarketItem i = item();
        long q = 250;
        assertTrue(PricingEngine.buyCost(i, q) > PricingEngine.sellProceeds(i, q),
                "buying then selling the same quantity must not be profitable");
    }

    @Test
    void largeOrdersArePricedProgressively() {
        MarketItem i = item();
        // Doubling the order more than doubles the cost (curve steepens as you walk it).
        assertTrue(PricingEngine.buyCost(i, 400) > 2 * PricingEngine.buyCost(i, 200));
        // ...and yields progressively less per unit when selling.
        assertTrue(PricingEngine.sellProceeds(i, 400) < 2 * PricingEngine.sellProceeds(i, 200));
    }

    @Test
    void tradesMoveMidInTheRightDirection() {
        MarketItem i = item();
        assertTrue(PricingEngine.midAfterBuy(i, 100) > i.mid(), "buying pushes price up");
        assertTrue(PricingEngine.midAfterSell(i, 100) < i.mid(), "selling pushes price down");
    }

    @Test
    void midIsClampedToFloorAndCeiling() {
        MarketItem i = item();
        assertEquals(CEILING, PricingEngine.midAfterBuy(i, 1_000_000_000L), 1e-9);
        assertEquals(FLOOR, PricingEngine.midAfterSell(i, 1_000_000_000L), 1e-9);
    }

    @Test
    void reversionPullsTowardBase() {
        MarketItem high = item();
        Rows.setMid(high, 400);
        double revertedHigh = PricingEngine.revert(high);
        assertTrue(revertedHigh < 400 && revertedHigh > BASE, "an inflated price drifts back down toward base");

        MarketItem low = item();
        Rows.setMid(low, 40);
        double revertedLow = PricingEngine.revert(low);
        assertTrue(revertedLow > 40 && revertedLow < BASE, "a depressed price drifts back up toward base");
    }

    @Test
    void clampBounds() {
        assertEquals(5, PricingEngine.clamp(1, 5, 10), 1e-9);
        assertEquals(10, PricingEngine.clamp(99, 5, 10), 1e-9);
        assertEquals(7, PricingEngine.clamp(7, 5, 10), 1e-9);
    }

    @Test
    void effectiveSpreadIsUnchangedWithoutADiscount() {
        for (double modifier : new double[]{1.0, 1.5, 20.0, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertEquals(0.05, PricingEngine.effectiveSpread(0.05, 0.025, modifier), "modifier " + modifier);
        }
    }

    @Test
    void effectiveSpreadNeverDropsBelowTheMinimum() {
        assertEquals(0.04, PricingEngine.effectiveSpread(0.05, 0.025, 0.8), 1e-12);
        assertEquals(0.025, PricingEngine.effectiveSpread(0.05, 0.025, 0.5), 1e-12);
        for (double modifier : new double[]{0.3, 0.05, 0, -1, Double.NEGATIVE_INFINITY}) {
            double spread = PricingEngine.effectiveSpread(0.05, 0.025, modifier);
            assertEquals(0.025, spread, "modifier " + modifier);
            assertTrue(spread > 0);
        }
    }

    @Test
    void marketItemKeepsItsOwnCurveWithoutADiscount() {
        MarketItem plain = new MarketItem("x", "c", null, "", 100, 0.05, 1000, 0.01, 1, 1000, TradeMode.BOTH);
        assertSame(plain.curve(), plain.curveFor(0.5), "no minimum set: a perk can't touch the spread");
        MarketItem mayor = new MarketItem("x", "c", null, "", 100, 0.05, 0.025, 1000, 0.01, 1, 1000, TradeMode.BOTH);
        assertSame(mayor.curve(), mayor.curveFor(1.0));
        assertEquals(0.025, mayor.curveFor(0.1).spread());
        assertEquals(0.04, mayor.curveFor(0.8).spread(), 1e-12);
        assertEquals(mayor.curve().floor(), mayor.curveFor(0.5).floor());
        assertEquals(mayor.curve().ceiling(), mayor.curveFor(0.5).ceiling());
    }

    @Test
    void discountedRoundTripStillLoses() {
        MarketItem mayor = new MarketItem("x", "c", null, "", 100, 0.05, 0.025, 1000, 0.01, 1, 1000, TradeMode.BOTH);
        Curve curve = mayor.curveFor(0.5);
        double paid = PricingEngine.buyCost(curve, 100, 64);
        double back = PricingEngine.sellProceeds(curve, PricingEngine.midAfterBuy(curve, 100, 64), 64);
        assertTrue(back < paid, "the lowest spread still costs something on a round trip");
    }

    @Test
    void theSellTaxOnlyLowersWhatASalePays() {
        Curve plain = new Curve("x", 100, 0.05, 1000, 0.01, 1, 1000);
        Curve taxed = plain.withSellTax(0.1);
        assertEquals(PricingEngine.sellProceeds(plain, 100, 50) * 0.9, PricingEngine.sellProceeds(taxed, 100, 50), 1e-9);
        assertEquals(PricingEngine.sellPrice(plain, 100) * 0.9, PricingEngine.sellPrice(taxed, 100), 1e-9);
        assertEquals(PricingEngine.buyCost(plain, 100, 50), PricingEngine.buyCost(taxed, 100, 50));
        assertEquals(PricingEngine.midAfterSell(plain, 100, 50), PricingEngine.midAfterSell(taxed, 100, 50));
        assertSame(plain, plain.withSellTax(0));
        assertEquals(0.1, taxed.withSpread(0.02).sellTax());
    }

    @Test
    void aMayorPerkLowersTheSellTaxButNeverRaisesIt() {
        MarketItem i = item();
        i.setSellTax(0.1);
        assertEquals(0.05, i.curveFor(1, 0.5).sellTax(), 1e-12);
        assertEquals(0, i.curveFor(1, 0).sellTax());
        assertEquals(0, i.curveFor(1, -3).sellTax());
        assertEquals(0.1, i.curveFor(1, 2).sellTax());
        assertEquals(0.1, i.curveFor(1, Double.NaN).sellTax());
    }
}
