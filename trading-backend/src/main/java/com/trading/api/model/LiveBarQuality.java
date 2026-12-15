package com.trading.api.model;

import java.time.Instant;

/** Latest intraday observations only. Historical indicator windows have their own timeframes. */
public enum LiveBarQuality {
    FRESH, MISSING, NO_TIMESTAMP, FUTURE, STALE, INVALID_PRICE;

    public static LiveBarQuality assess(Bar bar, Instant now) {
        if (bar == null) return MISSING;
        if (bar.timestamp() == null) return NO_TIMESTAMP;
        if (bar.timestamp().isAfter(now)) return FUTURE;
        if (bar.timestamp().isBefore(now.minusSeconds(300))) return STALE;
        if (!Double.isFinite(bar.close()) || bar.close() <= 0) return INVALID_PRICE;
        return FRESH;
    }

    public static boolean usable(Bar bar) {
        return assess(bar, Instant.now()) == FRESH;
    }
}
