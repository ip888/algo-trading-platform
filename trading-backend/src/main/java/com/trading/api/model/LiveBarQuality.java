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

    /** Strict fallback only. Timestamp is the start of a completed minute. */
    public static Bar completedMinute(java.util.List<Bar> bars, Instant now) {
        if (bars == null || bars.size() != 1) return null;
        var bar = bars.getFirst();
        if (assess(bar, now) != FRESH || bar.timestamp().getNano() != 0
                || bar.timestamp().getEpochSecond() % 60 != 0
                || bar.timestamp().isAfter(now.minusSeconds(60)) || bar.volume() <= 0
                || !(bar.low() > 0 && bar.low() <= Math.min(bar.open(), bar.close())
                    && Double.isFinite(bar.high()) && bar.high() >= Math.max(bar.open(), bar.close()))) return null;
        return bar;
    }

    public static boolean usable(Bar bar) {
        return assess(bar, Instant.now()) == FRESH;
    }
}
