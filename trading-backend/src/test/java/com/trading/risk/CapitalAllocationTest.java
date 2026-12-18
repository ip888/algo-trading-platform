package com.trading.risk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CapitalAllocationTest {
    @Test
    void availableCashAndEquityBoundMarginBuyingPower() {
        assertEquals(9.9, CapitalAllocation.maxCashFundedShares(100, 1000, 1000, 4000, .01), 1e-12);
        assertEquals(9.9, CapitalAllocation.maxCashFundedShares(100, 1000, 5000, 6000, .01), 1e-12);
    }

    @Test
    void dynamicallyUsesRemainingCashAboveReserveButRetainsBrokerBuffer() {
        assertEquals(.2, CapitalAllocation.maxCashFundedShares(100, 1000, 30, 4000, .01), 1e-12);
        assertEquals(.9, CapitalAllocation.maxCashFundedShares(100, 1000, 400, 100, .01), 1e-12);
        // Keep the existing 5% buffer where it is stricter than the cash reserve.
        assertEquals(3.8, CapitalAllocation.maxCashFundedShares(100, 1000, 500, 400, .01), 1e-12);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, 9, 4000, .01), 0);
        // Pass available non-marginable capacity, not the inflated total BP.
        assertEquals(.10, CapitalAllocation.maxCashFundedShares(100, 1000, 400,
            Math.min(4000, 20), .01), 1e-12);
    }

    @Test
    void invalidValuesDoNotCreateBuyingCapacity() {
        assertEquals(0, CapitalAllocation.maxCashFundedShares(Double.NaN, 1000, 900, 4000, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, Double.POSITIVE_INFINITY, 900, 4000, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, Double.NaN, 4000, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, 900, Double.POSITIVE_INFINITY, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, -1, 4000, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, 900, -1, .01), 0);
        assertEquals(0, CapitalAllocation.maxCashFundedShares(100, 1000, 900, 4000, -.01), 0);
    }

    @Test
    void minimumAllocationCannotOverrideRiskOrHardCap() {
        assertEquals(0, CapitalAllocation.boundedShares(.01, 1000, 100, .2, .02), 0);
        assertEquals(0, CapitalAllocation.boundedShares(5, 1000, 100, .1, .2), 0);
        assertEquals(2, CapitalAllocation.boundedShares(5, 1000, 100, .2, .02), 0);
        assertEquals(0, CapitalAllocation.boundedShares(0, 1000, 100, .2, .02), 0);
        assertEquals(0, CapitalAllocation.boundedShares(Double.NaN, 1000, 100, .2, .02), 0);
        assertEquals(.15, CapitalAllocation.boundedFraction(.25, .15), 0);
        assertEquals(.25, CapitalAllocation.boundedFraction(.25, .40), 0);
    }
}
