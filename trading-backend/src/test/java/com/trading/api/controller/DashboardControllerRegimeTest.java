package com.trading.api.controller;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DashboardControllerRegimeTest {
    @Test void exposesOnlyExecutionRegimesEvenWhenIndexIsMissing() {
        for (var r : MarketRegime.values())
            assertEquals(r.name(),DashboardController.executionRegime(r.name()));
        assertEquals("UNKNOWN",DashboardController.executionRegime(null));
        assertEquals("UNKNOWN",DashboardController.executionRegime("BULLISH"));
        assertEquals("UNKNOWN",DashboardController.executionRegime(""));
    }
}
