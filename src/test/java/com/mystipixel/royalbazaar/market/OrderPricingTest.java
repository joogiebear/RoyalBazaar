package com.mystipixel.royalbazaar.market;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrderPricingTest {

    private static final Curve CURVE = new Curve("minecraft:wheat", 10, 0.05, 1000, 0.02, 1, 100);

    @Test
    void theExactPriceOfOneUnitFillsOne() {
        assertEquals(1, OrderPricing.buyable(CURVE, 10, OrderPricing.nextBuy(CURVE, 10), 50));
        assertEquals(1, OrderPricing.sellable(CURVE, 10, OrderPricing.nextSell(CURVE, 10), 50));
        assertEquals(0, OrderPricing.buyable(CURVE, 10, OrderPricing.nextBuy(CURVE, 10) - 0.001, 50));
        assertEquals(0, OrderPricing.sellable(CURVE, 10, OrderPricing.nextSell(CURVE, 10) + 0.001, 50));
    }

    @Test
    void everyFilledUnitKeepsToTheLimitAndTheNextWouldNot() {
        for (double limit = 10.5; limit < 40; limit += 1.7) {
            int qty = OrderPricing.buyable(CURVE, 10, limit, 100_000);
            assertTrue(OrderPricing.nextBuy(CURVE, PricingEngine.midAfterBuy(CURVE, 10, qty - 1)) <= limit * (1 + 1e-8));
            assertTrue(OrderPricing.nextBuy(CURVE, PricingEngine.midAfterBuy(CURVE, 10, qty)) > limit);
            assertTrue(PricingEngine.buyCost(CURVE, 10, qty) <= limit * qty);
        }
        for (double limit = 9.5; limit > 1; limit -= 0.7) {
            int qty = OrderPricing.sellable(CURVE, 10, limit, 100_000);
            assertTrue(OrderPricing.nextSell(CURVE, PricingEngine.midAfterSell(CURVE, 10, qty - 1)) >= limit * (1 - 1e-8));
            assertTrue(OrderPricing.nextSell(CURVE, PricingEngine.midAfterSell(CURVE, 10, qty)) < limit);
            assertTrue(PricingEngine.sellProceeds(CURVE, 10, qty) >= limit * qty);
        }
    }

    @Test
    void neverMoreThanWanted() {
        assertEquals(7, OrderPricing.buyable(CURVE, 10, 90, 7));
        assertEquals(7, OrderPricing.sellable(CURVE, 10, 1, 7));
    }

    @Test
    void aSellTaxCountsAgainstTheLimit() {
        Curve taxed = CURVE.withSellTax(0.1);
        assertEquals(0, OrderPricing.sellable(taxed, 10, OrderPricing.nextSell(CURVE, 10), 5));
        assertEquals(1, OrderPricing.sellable(taxed, 10, OrderPricing.nextSell(CURVE, 10) * 0.9, 5));
    }
}
