package com.trading.risk;

/**
 * Pure limits for a long entry. All monetary inputs are in account currency and
 * {@code price} is currency per share. The result is always a share quantity.
 * This class cannot create orders, modify broker state, or allocate more than
 * the explicitly configured risk budget.
 */
public final class CapitalAllocation {
    private static final double BUYING_POWER_BUFFER = 0.95;

    private CapitalAllocation() {}

    /** Optimistic price limit used only for ordering and historical coverage.
     * Pass the lower of overall and non-marginable buying power.
     * All final sizing and funding checks remain mandatory. */
    public static double scanCeiling(com.trading.config.Config config, double equity, double cash, double buyingPower) {
        double reserve = config.getSmartCapitalReservePercent();
        double cashLimit = maxCashFundedShares(
                1.0, equity, cash,
                buyingPower, reserve);
        double tierLimit = equity * CapitalTierManager.getParameters(equity).maxPositionPercent();
        double fraction = config.getPositionSizingMaxPercent();
        if ("FIXED".equals(config.getPositionSizingMethod()))
            fraction = Math.min(fraction, config.getPositionSizingFixedPercent());
        double configured = deployableEquity(equity, reserve) * fraction;
        return Math.min(cashLimit, Math.min(tierLimit, configured));
    }

    public static boolean validFraction(double fraction) {
        return Double.isFinite(fraction) && fraction >= 0.0 && fraction <= 1.0;
    }

    public static double deployableEquity(double equity, double reservePercent) {
        if (!positiveFinite(equity) || !validFraction(reservePercent)) return 0.0;
        return equity * (1.0 - reservePercent);
    }

    /**
     * Pass the authoritative, available buying power, capped by non-marginable
     * buying power if available. This per-decision cap alone does not prove there
     * are no pending BUY commitments: margin buying power may exceed remaining
     * cash despite accepted but unfilled orders. Any unresolved submission or
     * incomplete order inventory must still be handled by the existing intent gate.
     *
     * Keep the configured equity reserve in cash and the existing 5% buying-power
     * buffer. Do not substitute buying power for cash (margin may inflate it).
     */
    public static double maxCashFundedShares(double price, double equity,
                                             double cash, double buyingPower,
                                             double reservePercent) {
        if (!positiveFinite(price) || !positiveFinite(equity)
                || !Double.isFinite(cash) || !Double.isFinite(buyingPower)
                || !validFraction(reservePercent)) return 0.0;
        double reserve = equity * reservePercent;
        double cashAvailable = Math.max(0.0, cash - reserve);
        double notional = Math.min(cashAvailable, deployableEquity(equity, reservePercent));
        // An accepted BUY may already reduce available non-margin capacity,
        // while raw cash does not fall until the fill. Reserve from that
        // remaining capacity as well, rather than spending reserved cash.
        notional = Math.min(notional, Math.max(0.0, buyingPower - reserve));
        notional = Math.min(notional, Math.max(0.0, buyingPower * BUYING_POWER_BUFFER));
        double shares = notional / price;
        return positiveFinite(shares) ? shares : 0.0;
    }

    /** An adaptive policy may reduce, or restore, but never exceed a configured cap. */
    public static double boundedFraction(double configured, double adaptive) {
        if (!validFraction(configured) || !validFraction(adaptive)) return 0.0;
        return Math.min(configured, adaptive);
    }

    /**
     * A minimum allocation is an eligibility threshold, not permission to increase
     * a smaller request. In particular, never override a stop-distance risk cap.
     */
    public static double boundedShares(double requestedShares, double deployable,
                                       double price, double maxFraction, double minFraction) {
        if (!positiveFinite(requestedShares) || !positiveFinite(deployable)
                || !positiveFinite(price) || !validFraction(maxFraction)
                || !validFraction(minFraction)) return 0.0;
        double capped = Math.min(requestedShares, deployable * maxFraction / price);
        double minimum = deployable * minFraction / price;
        return positiveFinite(capped) && Double.isFinite(minimum) && capped >= minimum
                ? capped : 0.0;
    }

    private static boolean positiveFinite(double value) {
        return Double.isFinite(value) && value > 0.0;
    }
}
