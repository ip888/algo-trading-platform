package com.trading.persistence;

/** Last successfully recorded session observations, separate from broker activity reconciliation. */
public record SessionRiskCheckpoint(double baseline, double low, int losses) {
    public SessionRiskCheckpoint {
        if (!Double.isFinite(baseline) || baseline <= 0 || !Double.isFinite(low)
                || low <= 0 || low > baseline || losses < 0) {
            throw new IllegalArgumentException("Invalid session risk checkpoint");
        }
    }
}
