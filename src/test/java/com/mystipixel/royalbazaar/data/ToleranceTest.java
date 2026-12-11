package com.mystipixel.royalbazaar.data;

import com.mystipixel.royalbazaar.market.Curve;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToleranceTest {

    @Test
    void toleranceFollowsTheSpreadTheTradeWasQuotedOn() {
        Curve curve = new Curve("x", 100, 0.05, 1000, 0.01, 1, 1000);
        assertEquals(2.5, BazaarDatabase.tolerance(curve, 100), 1e-12);
        assertEquals(1.25, BazaarDatabase.tolerance(curve.withSpread(0.025), 100), 1e-12,
                "a mayor discount narrows how far the price may move");
    }
}
