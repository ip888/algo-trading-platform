package com.trading.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Moving Average Convergence Divergence (MACD) Strategy.
 * Standard Trend Following strategy:
 * - Buy when MACD crosses ABOVE Signal line (Bullish Crossover)
 * - Sell when MACD crosses BELOW Signal line (Bearish Crossover)
 */
public final class MACDStrategy implements TradingStrategy {
    private static final Logger logger = LoggerFactory.getLogger(MACDStrategy.class);
    private static final int FAST_PERIOD = 12;
    private static final int SLOW_PERIOD = 26;
    private static final int SIGNAL_PERIOD = 9;

    @Override
    public TradingSignal evaluate(String symbol, double currentPrice, double positionQty) {
        return new TradingSignal.Hold("MACD requires history");
    }

    public TradingSignal evaluateWithHistory(String symbol, double currentPrice, double positionQty, List<Double> history) {
        return evaluateWithHistory(symbol, currentPrice, positionQty, history, 0.10);
    }

    /**
     * Evaluate with a custom histogram threshold for tighter entry conditions.
     * Pass 0.20 in RANGE_BOUND regime to require stronger trend confirmation before entry.
     */
    public TradingSignal evaluateWithHistory(String symbol, double currentPrice, double positionQty, List<Double> history, double histogramThreshold) {
        // The first complete signal is at index 33. One more bar gives a pair.
        if (history.size() < SLOW_PERIOD + SIGNAL_PERIOD) {
            return new TradingSignal.Hold("Insufficient history for MACD");
        }
        if (!Double.isFinite(histogramThreshold) || history.stream().anyMatch(
                p -> p == null || !Double.isFinite(p) || p <= 0))
            return new TradingSignal.Hold("Invalid MACD input");
        var pair = lines(history);
        double macdLine = pair.current();
        double signalLine = pair.signal();
        double prevMacdLine = pair.previous();
        double prevSignalLine = pair.previousSignal();

        double histogram = macdLine - signalLine;
        double prevHistogram = prevMacdLine - prevSignalLine;

        logger.debug("MACD Strategy: Price={}, MACD={}, Signal={}, Hist={} (prev={}) threshold={}",
            currentPrice, String.format("%.2f", macdLine), String.format("%.2f", signalLine),
            String.format("%.2f", histogram), String.format("%.2f", prevHistogram),
            String.format("%.2f", histogramThreshold));

        // Strong Uptrend: MACD above signal, histogram growing, AND was already positive last bar.
        // Two consecutive bars with a positive and expanding histogram = confirmed momentum, not a
        // single-bar whipsaw. Single-bar crossovers are intentionally removed — they fire on every
        // daily chop and produce the majority of false entries (historically ~79% loss rate).
        // In RANGE_BOUND regime, histogramThreshold=0.20 (vs default 0.10) requires stronger signal.
        boolean strongUptrend = macdLine > signalLine
            && histogram > prevHistogram
            && histogram > histogramThreshold
            && prevHistogram > 0;

        // Sustained Uptrend: used in WEAK_BULL (histogramThreshold=0.0) for established trends.
        // In a slow VIX=12 grind-up, MACD crossed bullish days ago and the histogram has peaked —
        // it's positive but flat, so "growing" permanently fails. This catches the trade.
        // Requires both bars clearly positive (> 0.05) to exclude near-zero/crossing situations.
        boolean sustainedUptrend = histogramThreshold <= 0.0
            && macdLine > signalLine
            && histogram > 0.05
            && prevHistogram > 0.05;

        // Bearish Crossover: MACD crosses BELOW Signal
        boolean bearishCrossover = prevMacdLine >= prevSignalLine && macdLine < signalLine;

        if ((strongUptrend || sustainedUptrend) && positionQty == 0) {
            String mode = strongUptrend ? "Growing" : "Sustained";
            var reason = String.format("MACD Buy (%s Uptrend): %.2f / %.2f", mode, macdLine, signalLine);
            logger.info("{}: BUY signal - {}", symbol, reason);
            return new TradingSignal.Buy(reason);
        } else if (bearishCrossover && positionQty > 0) {
            var reason = String.format("MACD Bearish Crossover (%.2f / %.2f)", macdLine, signalLine);
            logger.info("{}: SELL signal - {}", symbol, reason);
            return new TradingSignal.Sell(reason);
        }

        // Provide detailed context for HOLD decision
        String trend = histogram > 0 ? "bullish" : "bearish";
        String context;
        if (positionQty > 0) {
            context = String.format("MACD=%.2f, Signal=%.2f (%s, have position, waiting for crossover to sell)", 
                macdLine, signalLine, trend);
        } else {
            context = histogram <= 0 ? "MACD nonpositive"
                    : prevHistogram <= 0 ? "MACD first positive"
                    : histogram <= prevHistogram ? "MACD not growing" : "MACD below threshold";
        }
        return new TradingSignal.Hold(context);
    }

    record Lines(double previous, double previousSignal, double current, double signal) {}

    /** Seed each EMA once. Both observations share the same history and recursion. */
    static Lines lines(List<Double> prices) {
        if (prices.size() < SLOW_PERIOD + SIGNAL_PERIOD) throw new IllegalArgumentException("Missing MACD history");
        double fast = 0, slow = 0, macd = 0, signal = 0, prev = 0, prevSignal = 0;
        for (int i = 0; i < prices.size(); i++) {
            double p = prices.get(i);
            fast += (p - fast) * (i < FAST_PERIOD ? 1.0/(i+1) : 2.0/(FAST_PERIOD+1));
            slow += (p - slow) * (i < SLOW_PERIOD ? 1.0/(i+1) : 2.0/(SLOW_PERIOD+1));
            if (i < SLOW_PERIOD - 1) continue;
            prev = macd;
            prevSignal = signal;
            macd = fast - slow;
            int count = i - SLOW_PERIOD + 2;
            signal += (macd - signal) * (count <= SIGNAL_PERIOD ? 1.0/count : 2.0/(SIGNAL_PERIOD+1));
        }
        return new Lines(prev,prevSignal,macd,signal);
    }
}
