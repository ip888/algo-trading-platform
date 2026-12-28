package com.trading.analysis;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.analysis.MarketRegimeDetector.MarketRegimeAnalysis;
import com.trading.analysis.MarketRegimeDetector.VolatilitySource;
import com.trading.strategy.TradingSignal;

/** Entry policy only. Unknown data never authorizes increasing exposure. */
public final class EntryRegimePolicy {
    private EntryRegimePolicy() {}

    public record Decision(MarketRegime regime, boolean known) {
        public boolean admits(MarketRegime scanned) {
            return known && regime != null && regime != MarketRegime.HIGH_VOLATILITY && regime == scanned;
        }
    }

    public static Decision resolve(MarketRegimeAnalysis a, double minConfidence) {
        if (a != null && (a.regime() == MarketRegime.HIGH_VOLATILITY
                || (a.volatilitySource() == VolatilitySource.VIX && a.vix() > 25.0))) {
            return new Decision(MarketRegime.HIGH_VOLATILITY, true);
        }
        if (a == null || a.regime() == null || !a.dataAvailable()
                || !Double.isFinite(a.confidence()) || !Double.isFinite(minConfidence)
                || !Double.isFinite(a.vix()) || a.vix() <= 0) {
            return new Decision(MarketRegime.RANGE_BOUND, false);
        }
        // Low confidence cannot turn a bearish realized-mode scan into an eligible range entry.
        if (a.volatilitySource() == VolatilitySource.SPY_REALIZED
                && (a.regime() == MarketRegime.WEAK_BEAR || a.regime() == MarketRegime.STRONG_BEAR)) {
            return new Decision(a.regime(), true);
        }
        return new Decision(a.confidence() < minConfidence ? MarketRegime.RANGE_BOUND : a.regime(), true);
    }

    public static Decision simple(com.trading.filters.VolatilityFilter.Observation reading) {
        if (reading == null || reading.source() == null || reading.source() == VolatilitySource.UNAVAILABLE)
            return new Decision(MarketRegime.RANGE_BOUND, false);
        if (reading.source() == VolatilitySource.VIXY_PROXY)
            return new Decision(MarketRegime.RANGE_BOUND, true);
        double vix = reading.vix();
        if (!Double.isFinite(vix) || vix <= 0) return new Decision(MarketRegime.RANGE_BOUND, false);
        return new Decision(vix > 25 ? MarketRegime.HIGH_VOLATILITY :
                vix >= 20 ? MarketRegime.STRONG_BEAR : MarketRegime.STRONG_BULL, true);
    }

    /** An independent realized-risk signal can only authorize a first, protected long. */
    public static boolean conservativeLong(String symbol, java.util.List<String> longUniverse,
            java.util.List<String> inverseUniverse, boolean held, boolean scalp, MarketRegime regime) {
        return !held && !scalp && symbol != null
                && (regime == MarketRegime.RANGE_BOUND || regime == MarketRegime.WEAK_BULL
                        || regime == MarketRegime.STRONG_BULL)
                && longUniverse != null && longUniverse.contains(symbol)
                && inverseUniverse != null && !inverseUniverse.contains(symbol);
    }

    public static double conservativeShares(double approved) {
        return Double.isFinite(approved) && approved >= 1.0 ? 1.0 : 0.0;
    }

    public static TradingSignal filter(TradingSignal signal, MarketRegime regime) {
        if ((regime == null || regime == MarketRegime.HIGH_VOLATILITY)
                && (signal instanceof TradingSignal.Buy || signal instanceof TradingSignal.ScalpBuy)) {
            return new TradingSignal.Hold("Exit-only regime");
        }
        return signal;
    }
}
