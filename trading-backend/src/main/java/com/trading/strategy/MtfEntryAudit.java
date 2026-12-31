package com.trading.strategy;

import com.trading.analysis.MultiTimeframeAnalyzer.*;
import java.util.EnumMap;

import static com.trading.analysis.MultiTimeframeAnalyzer.SignalType.*;
import static com.trading.analysis.MultiTimeframeAnalyzer.Timeframe.*;
import static com.trading.analysis.MultiTimeframeAnalyzer.TrendDirection.*;

/** Non-executing alternative for a flat long candidate. The result is diagnostic only. */
public final class MtfEntryAudit {
    private MtfEntryAudit() {}

    public enum Route { UNAVAILABLE, BEARISH, EXTENDED, MIXED, RECOVERY, CONFIRMED }
    public enum Outcome { HOLD, FILTERED_BUY, BUY, UNAVAILABLE, ERROR }
    public record Observation(Route route, Outcome outcome) {
        public String code() { return "SHADOW_" + route + "_" + outcome; }
    }

    private static boolean up(TimeframeSignal s) {
        return s.trend() == STRONG_UP || s.trend() == WEAK_UP;
    }
    private static boolean down(TimeframeSignal s) {
        return s.trend() == STRONG_DOWN || s.trend() == WEAK_DOWN;
    }
    private static boolean supports(TimeframeSignal s) {
        return up(s) && s.signal() == BUY;
    }

    // Only the 15m / hourly / daily contract is evaluated. A neutral chart
    // contributes no vote. Opposing strength cannot increase confirmation.
    static Route route(MultiTimeframeAnalysis a) {
        if (a == null || a.signals() == null || a.signals().size() != 3) return Route.UNAVAILABLE;
        var frames = new EnumMap<Timeframe, TimeframeSignal>(Timeframe.class);
        for (var s : a.signals()) {
            if (s == null || s.timeframe() == null || s.trend() == null || s.signal() == null
                    || !Double.isFinite(s.currentPrice()) || s.currentPrice() <= 0
                    || !Double.isFinite(s.sma20()) || s.sma20() <= 0
                    || !Double.isFinite(s.sma50()) || s.sma50() <= 0
                    || frames.put(s.timeframe(), s) != null) return Route.UNAVAILABLE;
        }
        var entry = frames.get(FIFTEEN_MIN);
        var hour = frames.get(ONE_HOUR);
        var day = frames.get(ONE_DAY);
        if (entry == null || hour == null || day == null) return Route.UNAVAILABLE;
        if (down(entry) || down(hour) || down(day) || entry.signal() == SELL) return Route.BEARISH;
        if (up(entry) && !supports(entry)) return Route.EXTENDED;
        if (supports(entry) && (supports(hour) || supports(day))) return Route.CONFIRMED;
        if (entry.trend() == NEUTRAL && entry.signal() == HOLD && (supports(hour) || supports(day))
                && (!up(hour) || supports(hour)) && (!up(day) || supports(day))
                && entry.currentPrice() >= entry.sma20() && entry.currentPrice() < entry.sma20() * 1.03)
            return Route.RECOVERY;
        return Route.MIXED;
    }

    static boolean admits(Route route) {
        return route == Route.CONFIRMED || route == Route.RECOVERY;
    }
}
