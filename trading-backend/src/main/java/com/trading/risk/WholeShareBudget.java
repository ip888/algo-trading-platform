package com.trading.risk;

import com.trading.config.Config;

public final class WholeShareBudget {
    private WholeShareBudget() {}

    /** Optimistic price limit used only for ordering and historical coverage.
     * Pass the lower of overall and non-marginable buying power.
     * All final sizing and funding checks remain mandatory. */
    public static double scanCeiling(Config config, double equity, double cash, double buyingPower) {
        double reserve = config.getSmartCapitalReservePercent();
        double cashLimit = CapitalAllocation.maxCashFundedShares(
                1.0, equity, cash,
                buyingPower, reserve);
        double tierLimit = equity * CapitalTierManager.getParameters(equity).maxPositionPercent();
        double fraction = config.getPositionSizingMaxPercent();
        if ("FIXED".equals(config.getPositionSizingMethod()))
            fraction = Math.min(fraction, config.getPositionSizingFixedPercent());
        double configured = CapitalAllocation.deployableEquity(equity, reserve) * fraction;
        return Math.min(cashLimit, Math.min(tierLimit, configured));
    }
}
