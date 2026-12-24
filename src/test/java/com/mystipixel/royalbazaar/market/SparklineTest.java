package com.mystipixel.royalbazaar.market;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SparklineTest {

    @Test
    void theLowestAndHighestPricesFillTheHeight() {
        assertEquals("▁█▁", Sparkline.of(new double[]{10, 20, 10}));
        assertEquals("▁▂▃▄▅▆▇█", Sparkline.of(new double[]{1, 2, 3, 4, 5, 6, 7, 8}));
    }

    @Test
    void aGapRepeatsTheLastPriceAndAMissingStartIsLeftOut() {
        assertEquals("▁▁█", Sparkline.of(new double[]{0, 0, 10, 0, 20}));
    }

    @Test
    void aPriceThatBarelyMovesIsAFlatLine() {
        assertEquals("▄▄", Sparkline.of(new double[]{100, 100.01}));
    }

    @Test
    void oneSnapshotIsNoGraph() {
        assertEquals("", Sparkline.of(new double[]{0, 5, 0}));
        assertEquals("", Sparkline.of(new double[0]));
    }
}
