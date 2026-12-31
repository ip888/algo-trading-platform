package com.trading.strategy;

import com.trading.analysis.DecisionCycle;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.*;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opening Range Breakout (ORB) strategy.
 *
 * Defines the "opening range" as the high and low of the first ORB_MINUTES (30) minutes
 * after the 9:30am ET market open. A breakout above that high is a BUY signal; a breakdown
 * below the low while holding a position is a SELL signal.
 *
 * Why this has edge over MACD/RSI:
 *   MACD and RSI are lagging — they confirm moves that have already started. ORB identifies
 *   a structural price level (the range defined by the first half-hour auction) and enters
 *   the first time price decisively clears it. Institutional desks use ORB because the opening
 *   range represents real supply/demand equilibrium, not a mathematical derivative of past prices.
 *
 * Active window: 10:00am – 11:30am ET (after range is established, before lunch slows momentum).
 *   Outside this window the strategy returns HOLD, deferring to MACD/MTF signals.
 *
 * ORB levels are computed once per trading day per symbol and cached. The cache resets
 * automatically when a new trading day begins (date check on each evaluate() call).
 */
public class OpeningRangeBreakoutStrategy {
    private static final Logger logger = LoggerFactory.getLogger(OpeningRangeBreakoutStrategy.class);

    // A cold start at 11:29 ET must still include 09:30, even with a forming bar.
    private static final int ORB_FETCH_BARS = 121;
    private static final int OPENING_MINUTES = 30;
    private static final ZoneId ET = ZoneId.of("America/New_York");

    // Breakout confirmation: price must exceed range boundary by this % to avoid false breakouts.
    // 0.05% (~3¢ on a $57 stock) was too thin — barely-above breakouts reverse immediately.
    // 0.20% requires a real move beyond the level before committing capital.
    private static final double BREAKOUT_BUFFER_PCT = 0.20;

    record OrbLevel(double high, double low, LocalDate date) {
        double breakoutAbove() { return high * (1.0 + BREAKOUT_BUFFER_PCT / 100.0); }
        double breakdownBelow() { return low * (1.0 - BREAKOUT_BUFFER_PCT / 100.0); }
        double rangeWidth() { return (high - low) / low * 100.0; }
    }

    private final ConcurrentHashMap<String, OrbLevel> levels = new ConcurrentHashMap<>();

    // Overridable clock — replaced by the backtest harness to replay historical days.
    // Default behavior (real wall clock) is unchanged for live trading.
    private java.util.function.Supplier<ZonedDateTime> nowSupplier = () -> ZonedDateTime.now(ET);

    /** Visible for the backtest harness — injects a fixed/moving clock instead of the real one. */
    public void setNowSupplier(java.util.function.Supplier<ZonedDateTime> supplier) {
        this.nowSupplier = supplier;
    }

    /**
     * Evaluate ORB signal for a symbol.
     *
     * Returns BUY on first confirmed breakout above ORB high (morning power hour only).
     * Returns SELL when holding and price breaks below ORB low.
     * Returns HOLD in all other cases (before range is set, inside range, outside active window).
     */
    public TradingSignal evaluate(String symbol, double currentPrice, double positionQty,
                                  BrokerClient client) {
        if (!Double.isFinite(currentPrice) || currentPrice <= 0) {
            return new TradingSignal.Hold("Invalid ORB price");
        }
        var etNow = nowSupplier.get().withZoneSameInstant(ET);
        var today = etNow.toLocalDate();
        var currentTime = etNow.toLocalTime();

        var orbEnd = LocalTime.of(10, 0);      // range complete at 10:00am
        var activeEnd = LocalTime.of(11, 30);  // ORB BUY signals valid until 11:30am

        // Exit signal is valid all day (not just morning) — if structure fails, sell
        var level = levels.get(symbol);

        // A restart must not disable a structural exit for the rest of the day.
        // Recover only for existing longs after the entry window has closed.
        if (currentTime.isBefore(orbEnd) || !currentTime.isBefore(LocalTime.of(16, 0))
                || (!currentTime.isBefore(activeEnd) && !(positionQty > 0))) {
            return new TradingSignal.Hold("outside ORB active window");
        }

        // Compute ORB if not yet done for today
        if (level == null || !level.date().equals(today)) {
            int depth = Math.max(ORB_FETCH_BARS, 2 + (int) java.time.Duration.between(
                    LocalTime.of(9, 30), currentTime).toMinutes());
            level = computeOrb(symbol, today, client, depth);
            if (level == null) {
                return new TradingSignal.Hold("ORB not yet computed for " + symbol);
            }
            levels.put(symbol, level);
            logger.info("ORB {} range: low=${} high=${} width={}%",
                symbol,
                String.format("%.2f", level.low()),
                String.format("%.2f", level.high()),
                String.format("%.2f", level.rangeWidth()));
        }

        // SELL: holding position and ORB structure fails (price breaks range low)
        if (positionQty > 0 && level != null && level.date().equals(today)) {
            if (currentPrice < level.breakdownBelow()) {
                // SLF4J only supports "{}" placeholders, not Python-style "{:.1f}" — the old
                // format string left rangeWidth() unsubstituted (printed literally, value dropped).
                logger.info("ORB {} SELL — structure failed, price ${} below range low ${} (range was {}%)",
                    symbol, String.format("%.2f", currentPrice),
                    String.format("%.2f", level.low()), String.format("%.1f", level.rangeWidth()));
                return new TradingSignal.Sell(
                    String.format("ORB structure failed — below range low $%.2f", level.low()));
            }
        }

        // BUY: price clears ORB high (with buffer), no existing position
        if (positionQty == 0 && currentPrice > level.breakoutAbove()) {
            logger.info("ORB {} BUY — breakout above ${} (range ${}-${})",
                symbol,
                String.format("%.2f", level.high()),
                String.format("%.2f", level.low()),
                String.format("%.2f", level.high()));
            return new TradingSignal.Buy(
                String.format("ORB breakout above $%.2f (range $%.2f–$%.2f, width %.2f%%)",
                    level.high(), level.low(), level.high(), level.rangeWidth()));
        }

        return new TradingSignal.Hold(
            String.format("within ORB range [$%.2f–$%.2f]", level.low(), level.high()));
    }

    /** True if ORB BUY signals are currently active (10:00–11:30am ET). */
    public boolean isActiveWindow() {
        var t = nowSupplier.get().withZoneSameInstant(ET).toLocalTime();
        return !t.isBefore(LocalTime.of(10, 0)) && t.isBefore(LocalTime.of(11, 30));
    }

    /** True if an ORB level has been computed for this symbol today. */
    public boolean hasLevel(String symbol) {
        var level = levels.get(symbol);
        return level != null && level.date().equals(nowSupplier.get().withZoneSameInstant(ET).toLocalDate());
    }

    /** Visible for the backtest harness — clears cached ORB levels between simulated trading days. */
    public void clearLevels() {
        levels.clear();
    }

    /** Explicit offline data contract. Live clients always require thirty valid one-minute bars. */
    public interface FiveMinuteReplay {
        boolean useFiveMinuteOpeningRange();
    }

    private OrbLevel computeOrb(String symbol, LocalDate date, BrokerClient client, int depth) {
        try {
            int minutesPerBar = client instanceof FiveMinuteReplay replay
                    && replay.useFiveMinuteOpeningRange() ? 5 : 1;
            String frame = minutesPerBar + "Min";
            List<Bar> bars = DecisionCycle.history(client.getBars(symbol, frame, depth), frame);
            if (bars == null || bars.isEmpty()) return null;

            Instant openInstant = date.atTime(9, 30).atZone(ET).toInstant();
            Instant orbEndInstant = date.atTime(10, 0).atZone(ET).toInstant();

            double high = Double.MIN_VALUE;
            double low = Double.MAX_VALUE;
            var minutes = new HashSet<Instant>();
            for (Bar bar : bars) {
                Instant t = bar.timestamp();
                if (!t.isBefore(openInstant) && t.isBefore(orbEndInstant)) {
                    // Missing or conflicting minutes can hide the true high or low.
                    // Never cache a partial range, even when the feed is sparse.
                    if (t.getNano() != 0 || t.getEpochSecond() % (60L * minutesPerBar) != 0 || !minutes.add(t)
                            || !Double.isFinite(bar.high()) || !Double.isFinite(bar.low())
                            || !Double.isFinite(bar.open()) || !Double.isFinite(bar.close())
                            || bar.low() <= 0 || bar.low() > Math.min(bar.open(), bar.close())
                            || bar.high() < Math.max(bar.open(), bar.close()) || bar.volume() <= 0) {
                        return null;
                    }
                    high = Math.max(high, bar.high());
                    low = Math.min(low, bar.low());
                }
            }

            if (minutes.size() != OPENING_MINUTES / minutesPerBar) {
                logger.debug("ORB {} — insufficient bars in opening window ({} bars)", symbol, minutes.size());
                return null;
            }

            return new OrbLevel(high, low, date);
        } catch (Exception e) {
            logger.debug("ORB {} — bar fetch failed: {}", symbol, e.getMessage());
            return null;
        }
    }
}
