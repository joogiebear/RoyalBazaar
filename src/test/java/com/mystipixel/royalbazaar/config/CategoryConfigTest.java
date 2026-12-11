package com.mystipixel.royalbazaar.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CategoryConfigTest {

    @Test
    void npcBoundsLeaveAMissingSideAtTheConfiguredLimit() {
        assertArrayEquals(new double[]{60 / 1.02, 100 / 0.98},
                CategoryConfig.npcBounds(0.04, 8, 800, 100.0, 60.0), 1e-9);
        assertArrayEquals(new double[]{8, 100 / 0.98}, CategoryConfig.npcBounds(0.04, 8, 800, 100.0, null), 1e-9);
        assertArrayEquals(new double[]{60 / 1.02, 800}, CategoryConfig.npcBounds(0.04, 8, 800, null, 60.0), 1e-9);
        assertArrayEquals(new double[]{8, 800}, CategoryConfig.npcBounds(0.04, 8, 800, null, null), 1e-9);
    }

    @Test
    void npcBoundsNeverWidenTheConfiguredRange() {
        assertArrayEquals(new double[]{50, 60}, CategoryConfig.npcBounds(0.04, 50, 60, 1000.0, 1.0), 1e-9);
    }

    @Test
    void npcBoundsCollapseWhenEcoShopPaysMoreThanItCharges() {
        double[] bounds = CategoryConfig.npcBounds(0.04, 8, 800, 0.1, 1000.0);
        assertTrue(bounds[0] >= bounds[1]);
    }

    @Test
    void minSpreadIsTheConfiguredSpreadAtOne() {
        assertEquals(0.05, CategoryConfig.minSpread(0.05, 1.0));
        assertEquals(0.025, CategoryConfig.minSpread(0.05, 0.5), 1e-12);
    }

    // a smaller spread lowers the buy price and raises the sell price, so the bounds built for the lowest
    // spread are the narrow ones and hold for every spread above it
    @Test
    void boundsForTheLowestSpreadHoldForEveryWiderOne() {
        double spread = 0.04;
        double lowest = CategoryConfig.minSpread(spread, 0.5);
        double[] bounds = CategoryConfig.npcBounds(lowest, 8, 800, 100.0, 60.0);
        double[] plain = CategoryConfig.npcBounds(spread, 8, 800, 100.0, 60.0);
        assertTrue(bounds[0] >= plain[0] && bounds[1] <= plain[1], "the guard only narrows");
        for (double s = lowest; s <= spread + 1e-12; s += 0.001) {
            assertTrue(bounds[0] * (1 + s / 2) >= 60 - 1e-9, "buy at the floor >= EcoShop sell, spread " + s);
            assertTrue(bounds[1] * (1 - s / 2) <= 100 + 1e-9, "sell at the ceiling <= EcoShop buy, spread " + s);
        }
    }
}
