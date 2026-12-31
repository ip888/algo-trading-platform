package com.trading.strategy;

/** Bounded, symbol-free observations before combined entry checks. */
public enum StrategyGate {
    E2_ORB, E2_TREND, E2_MOMENTUM, E2_MEAN_REVERSION,
    E2_MARKET_RANGE, E2_MARKET_UP, E2_MARKET_DOWN, E2_MARKET_UNKNOWN, E2_MARKET_HIGH_VOLATILITY,
    E2_WEAK_BEAR_QUALITY, E2_RANGE_DEFERRED,
    E2_WAIT_SLOT, E2_REPEATED, E2_SELECTED, E2_NO_SETUP, E2_NO_DATA, E2_VETO, E2_PRICE,
    MACD_BUY, MACD_NONPOSITIVE, MACD_FIRST_POSITIVE, MACD_NOT_GROWING, MACD_THRESHOLD, MACD_OTHER,
    MOMENTUM_BUY, MOMENTUM_RSI, MOMENTUM_RSI_DIRECTION, MOMENTUM_RETURN, MOMENTUM_CONSISTENCY,
    MOMENTUM_TREND, MOMENTUM_EXTENSION, MOMENTUM_VOLATILITY, MOMENTUM_OTHER,
    MEAN_BUY, MEAN_FLAT, MEAN_DECLINING, MEAN_WAIT, MEAN_OTHER,
    MACD_RSI_HIGH, MACD_RSI_LOW, MACD_RSI_FADING,
    TREND_SMA20_DOWN, TREND_BELOW_SMA50, VOLUME_LOW, VOLUME_INVALID, INTRADAY_DOWN, MTF_GRADIENT,
    DAILY_CONFIRMED, DAILY_INVALID, STRONG_BEAR_BLOCK, INVERSE_OUTSIDE_BEAR, SCALP_BLOCK,
    WEAK_BEAR_STRICT, ORB_TREND, ORB_VOLUME, ORB_INTRADAY, ORB_OTHER;

    enum Family { MACD, MOMENTUM, MEAN }

    static StrategyGate classify(Family family, TradingSignal signal) {
        String reason = java.util.Objects.toString(signal.reason(), "");
        boolean buy = signal instanceof TradingSignal.Buy;
        return switch (family) {
            case MACD -> buy ? MACD_BUY : switch (reason) {
                case "MACD nonpositive" -> MACD_NONPOSITIVE;
                case "MACD first positive" -> MACD_FIRST_POSITIVE;
                case "MACD not growing" -> MACD_NOT_GROWING;
                case "MACD below threshold" -> MACD_THRESHOLD;
                default -> MACD_OTHER;
            };
            case MOMENTUM -> buy ? MOMENTUM_BUY : switch (reason) {
                case "Momentum gate RSI range" -> MOMENTUM_RSI;
                case "Momentum gate RSI direction" -> MOMENTUM_RSI_DIRECTION;
                case "Momentum gate return" -> MOMENTUM_RETURN;
                case "Momentum gate consistency" -> MOMENTUM_CONSISTENCY;
                case "Momentum gate trend" -> MOMENTUM_TREND;
                case "Momentum gate extension" -> MOMENTUM_EXTENSION;
                default -> reason.startsWith("Volatility too high") ? MOMENTUM_VOLATILITY : MOMENTUM_OTHER;
            };
            case MEAN -> buy ? MEAN_BUY
                    : reason.startsWith("MeanReversion: below") ? MEAN_DECLINING
                    : reason.startsWith("MeanReversion: flat") ? MEAN_FLAT
                    : reason.startsWith("Waiting:") ? MEAN_WAIT : MEAN_OTHER;
        };
    }
}
