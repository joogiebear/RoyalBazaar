package com.mystipixel.royalbazaar.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PluginConfigTest {

    @ParameterizedTest
    @CsvSource({"0.5, 0.5", "0.25, 0.25", "1, 1", "1.5, 1", "0, 0.5", "-0.2, 0.5", "NaN, 0.5"})
    void minSpreadMultiplierStaysAboveZeroAndAtMostOne(double raw, double expected) {
        assertEquals(expected, PluginConfig.minSpreadMultiplier(raw));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"0,0", "2.5,0.025", "90,0.9", "250,0.9", "-5,0", "NaN,0"})
    void sellTaxStaysBetweenNoneAndNinetyPercent(double percent, double expected) {
        assertEquals(expected, PluginConfig.sellTax(percent), 1e-12);
    }
}
