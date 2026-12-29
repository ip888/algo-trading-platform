package com.trading.strategy;

import com.trading.analysis.DecisionCycle;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.function.Supplier;

/**
 * Intraday scalp strategy using 15-minute bars.
 *
 * Entry conditions (all must be true):
 *   1. Time window: 9:45-11:30 AM ET (morning), 11:30 AM-1:00 PM ET (midday), or
 *      2:00-3:00 PM ET (afternoon) — see isInScalpWindow() for the exact boundaries
 *   2. RSI in range [rsiBuyMin, rsiBuyMax] (default 40–62) AND RSI ≥ 50 (bullish bias)
 *   3. Current price ≥ VWAP (calculated from all intraday bars so far today)
 *   4. Last bar's volume ≥ volumeMultiplier × 20-bar average (institutional confirmation)
 *   5. No cooldown active for this symbol (45 min between entries on the same symbol)
 *
 * Returns {@link TradingSignal.ScalpBuy} with tight SL/TP embedded in the signal, so
 * ProfileManager bypasses the profile's swing-trade targets and uses scalp-specific levels.
 *
 * Daily trade cap prevents over-trading on choppy days.
 * No entry if positionQty > 0 (scalps are flat-in / flat-out only).
 */
public class ScalpStrategy {
    private static final Logger logger = LoggerFactory.getLogger(ScalpStrategy.class);

    private static final ZoneId ET = ZoneId.of("America/New_York");
    private static final int RSI_PERIOD = 14;
    private static final int VOLUME_LOOKBACK = 20;

    private final BrokerClient client;
    private final Config config;
    // Overridable clock — replaced in tests to simulate specific times of day
    private Supplier<ZonedDateTime> nowSupplier = () -> ZonedDateTime.now(ET);

    // Static: shared across MAIN and EXPERIMENTAL instances so both profiles
    // contribute to the same daily limit (prevents 2×SCALP_MAX_DAILY_TRADES total).
    // AtomicInteger prevents a race on the check-then-increment sequence when both
    // profiles evaluate the same symbol concurrently.
    private static final java.util.concurrent.atomic.AtomicInteger dailyScalpCount =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile LocalDate lastCounterDate = null;

    // Per-symbol cooldown: after a scalp entry, block the same symbol for N minutes.
    // Prevents hammering the same symbol on every 20-second cycle when conditions hold.
    /**
     * Signal-time throttle, separate from the executed-entry cooldown below. A scalp signal now only
     * consumes the daily counter and the 45-min cooldown once an order has really been placed
     * ({@link #commitEntry}); before 2026-09-22 both were consumed inside evaluate(), so a signal
     * that a downstream gate dropped still burned a daily slot and locked the symbol for 45 min
     * (2026-09-21: the scalp counter read 9 while only 2 scalp trades executed). This short
     * throttle just keeps a persistently-rejected signal from re-firing every 10-20s cycle.
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> lastScalpAttemptMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final long ATTEMPT_THROTTLE_MS = 5 * 60_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> lastScalpEntryMs =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final long SYMBOL_COOLDOWN_MS = 45 * 60 * 1000L; // 45 minutes

    public ScalpStrategy(BrokerClient client, Config config) {
        this.client = client;
        this.config = config;
        logger.info("ScalpStrategy initialized: SL={}% TP={}% maxDaily={} window=[9:45–11:30, 14:00–15:00 ET]",
            config.getScalpStopLossPercent(), config.getScalpTakeProfitPercent(),
            config.getScalpMaxDailyTrades());
    }

    public TradingSignal evaluate(String symbol, double currentPrice, double positionQty) {
        if (!config.isScalpStrategyEnabled()) {
            return new TradingSignal.Hold("Scalp disabled");
        }
        if (positionQty > 0) {
            return new TradingSignal.Hold("Scalp: already in position");
        }

        resetDailyCounterIfNeeded();
        if (dailyScalpCount.get() >= config.getScalpMaxDailyTrades()) {
            return new TradingSignal.Hold(
                String.format("Scalp: daily limit reached (%d/%d)",
                    dailyScalpCount.get(), config.getScalpMaxDailyTrades()));
        }

        if (!isInScalpWindow()) {
            return new TradingSignal.Hold("Scalp: outside time window");
        }

        List<Bar> bars;
        try {
            bars = DecisionCycle.history(client.getBars(symbol, "15Min", 100), "15Min");
        } catch (Exception e) {
            logger.warn("Scalp {}: failed to fetch 15-min bars: {}", symbol, e.getMessage());
            return new TradingSignal.Hold("Scalp: bar fetch failed");
        }

        if (bars.size() < RSI_PERIOD + 2) {
            logger.warn("Scalp {}: only {} bars returned (need {}), skipping", symbol, bars.size(), RSI_PERIOD + 2);
            return new TradingSignal.Hold("Scalp: insufficient 15-min history");
        }

        // Noise filter (2026-10-01): skip the symbol entirely when its own typical 15-min bar
        // range already swallows the flat stop — widening the stop to compensate (tried first)
        // backtested WORSE (dilutes whatever quick-capture edge scalp has at least as much as it
        // removes noise-stops; see ScalpStrategy's effectiveStopAndTarget and the 2026-10-01
        // decision log entry). This instead declines the trade outright on a structurally
        // mismatched symbol, rather than taking it on worse terms.
        if (config.isScalpNoiseFilterEnabled()) {
            Double medianRangePct = medianBarRangePct(bars, config.getScalpVolatilityStopLookbackBars());
            if (medianRangePct != null && medianRangePct > 0) {
                double stopToNoiseRatio = config.getScalpStopLossPercent() / medianRangePct;
                if (stopToNoiseRatio < config.getScalpNoiseFilterMinRatio()) {
                    String reason = String.format(
                        "Scalp: %s too noisy for the stop (stop/medianRange=%.2fx < %.2fx min, median 15m range=%.2f%%)",
                        symbol, stopToNoiseRatio, config.getScalpNoiseFilterMinRatio(), medianRangePct);
                    logger.info(reason);
                    return new TradingSignal.Hold(reason);
                }
            }
        }

        LocalDate today = nowSupplier.get().toLocalDate();
        List<Bar> todayBars = bars.stream()
            .filter(b -> b.timestamp().atZone(ET).toLocalDate().equals(today))
            .toList();
        if (todayBars.isEmpty()) {
            // Log the most recent bar's date to diagnose IEX feed delay / wrong-day issue
            var lastBarDate = bars.isEmpty() ? "none" :
                bars.get(bars.size() - 1).timestamp().atZone(ET).toLocalDate().toString();
            logger.warn("Scalp {}: no intraday bars for today ({}) — most recent bar date: {}",
                symbol, today, lastBarDate);
            return new TradingSignal.Hold("Scalp: no intraday bars for VWAP");
        }

        // --- Indicators (extracted for testability) ---
        double[] ind = computeIndicators(currentPrice, bars, todayBars);
        double rsi = ind[0];
        double rsiPrev = ind[1];
        double vwap = ind[2];
        double volumeRatio = ind[3];

        double rsiBuyMin = config.getScalpRsiBuyMin();
        double rsiBuyMax = config.getScalpRsiBuyMax();
        double volMultiplier = config.getScalpVolumeMultiplier();

        // --- Entry conditions ---
        // RSI-in-range: fires whenever RSI is between rsiBuyMin and rsiBuyMax (default 40–62).
        // Previously required RSI to cross from <50 to ≥50 on the current bar — that crossover
        // never fired in WEAK_BULL because stocks open with RSI already >50 and stay there.
        boolean rsiInWindow = rsi >= rsiBuyMin && rsi <= rsiBuyMax;
        boolean rsiAbove50 = rsi >= 50.0;        // bullish bias — must be above midpoint
        boolean priceAboveVwap = vwap > 0 && currentPrice >= vwap;
        boolean volumeConfirmed = volumeRatio >= volMultiplier;
        boolean onCooldown = isOnCooldown(symbol);
        // Last 15-min bar must close above the previous bar — confirms upward momentum.
        // Without this, RSI+VWAP conditions can be met on a consolidating/declining stock
        // (XLE Aug 17: RSI=ok, VWAP=ok, vol=ok, but stock was flat→down, hit SL immediately).
        boolean lastBarUp = bars.size() >= 2 &&
            bars.get(bars.size() - 1).close() > bars.get(bars.size() - 2).close();

        logger.info("Scalp {}: RSI={} (prev={}) VWAP=${} price=${} vol={}x [inWindow={} rsiOk={} above50={} vwap={} vol={} barUp={} cooldown={}]",
            symbol,
            String.format("%.1f", rsi), String.format("%.1f", rsiPrev),
            String.format("%.2f", vwap), String.format("%.2f", currentPrice),
            String.format("%.1f", volumeRatio),
            isInScalpWindow(), rsiInWindow, rsiAbove50, priceAboveVwap, volumeConfirmed, lastBarUp, onCooldown);

        if (rsiInWindow && rsiAbove50 && priceAboveVwap && volumeConfirmed && lastBarUp && !onCooldown) {
            int count = dailyScalpCount.get() + 1; // prospective — committed only on execution
            lastScalpAttemptMs.put(symbol, nowSupplier.get().toInstant().toEpochMilli());
            String reason = String.format(
                "Scalp: RSI %.1f in window [%.0f–%.0f], above VWAP $%.2f, vol %.1f× avg [%d/%d today]",
                rsi, rsiBuyMin, rsiBuyMax, vwap, volumeRatio, count, config.getScalpMaxDailyTrades());
            logger.info("{}: SCALP BUY — {}", symbol, reason);
            double[] slTp = effectiveStopAndTarget(symbol, bars);
            return new TradingSignal.ScalpBuy(reason, slTp[0], slTp[1]);
        }

        // --- VWAP reclaim entry ---
        // When price crosses above VWAP from below with momentum, institutional buyers
        // are re-establishing positions at the day's average cost — reliable intraday signal.
        // Uses a slightly wider RSI window (45–65) since the reclaim itself confirms bullish bias.
        if (!onCooldown && vwap > 0 && bars.size() >= 2 && volumeConfirmed) {
            double prevClose = bars.get(bars.size() - 2).close();
            boolean vwapReclaim = prevClose < vwap && currentPrice >= vwap;
            boolean rsiBuilding = rsi >= 45.0 && rsi <= 65.0;
            if (vwapReclaim && rsiBuilding && lastBarUp) {
                int count = dailyScalpCount.get() + 1; // prospective — committed only on execution
                lastScalpAttemptMs.put(symbol, nowSupplier.get().toInstant().toEpochMilli());
                String reason = String.format(
                    "Scalp VWAP reclaim: $%.2f crossed above VWAP $%.2f, RSI=%.1f, vol=%.1f× [%d/%d today]",
                    currentPrice, vwap, rsi, volumeRatio, count, config.getScalpMaxDailyTrades());
                logger.info("{}: SCALP BUY (VWAP reclaim) — {}", symbol, reason);
                double[] slTp = effectiveStopAndTarget(symbol, bars);
                return new TradingSignal.ScalpBuy(reason, slTp[0], slTp[1]);
            }
        }

        String blockReason = !rsiInWindow ? String.format("RSI=%.1f outside [%.0f–%.0f]", rsi, rsiBuyMin, rsiBuyMax)
            : !rsiAbove50 ? String.format("RSI=%.1f below 50", rsi)
            : !priceAboveVwap ? String.format("price $%.2f below VWAP $%.2f", currentPrice, vwap)
            : !volumeConfirmed ? String.format("vol %.1f× < %.1f×", volumeRatio, volMultiplier)
            : !lastBarUp ? "last bar not up (flat/declining)"
            : String.format("cooldown (%.0f min remaining)", cooldownMinutesLeft(symbol));
        return new TradingSignal.Hold("Scalp: " + blockReason);
    }

    /**
     * Computes [rsi, rsiPrev, vwap, volumeRatio] from raw bars.
     * Package-private so tests can subclass and inject controlled indicator values,
     * keeping bar-generation complexity out of the test.
     */
    double[] computeIndicators(double currentPrice, List<Bar> bars, List<Bar> todayBars) {
        List<Double> closes = bars.stream().map(Bar::close).toList();
        double rsi = RSIStrategy.calculateRSI(closes, RSI_PERIOD);
        double rsiPrev = RSIStrategy.calculateRSI(closes.subList(0, closes.size() - 1), RSI_PERIOD);
        double vwap = calculateVWAP(todayBars);
        double volRatio = volumeRatio(bars);
        return new double[]{rsi, rsiPrev, vwap, volRatio};
    }

    /** VWAP = Σ(typical_price × volume) / Σ(volume) for today's bars. */
    double calculateVWAP(List<Bar> bars) {
        double sumTPV = 0.0;
        double sumV = 0.0;
        for (Bar bar : bars) {
            double tp = (bar.high() + bar.low() + bar.close()) / 3.0;
            sumTPV += tp * bar.volume();
            sumV += bar.volume();
        }
        return sumV > 0 ? sumTPV / sumV : 0.0;
    }

    /** Ratio of last complete bar's volume to the 20-bar lookback average (excluding the last bar). */
    double volumeRatio(List<Bar> bars) {
        int last = bars.size() - 1;
        // Skip the forming bar: its 15-min window hasn't closed, so volume is still accumulating.
        // Comparing incomplete volume to settled bars gives a misleadingly high ratio.
        Bar lastBar = bars.get(last);
        java.time.Instant barEnd = lastBar.timestamp().plusSeconds(15 * 60);
        // Use the injected clock (nowSupplier), not the real wall clock — matches every other
        // time check in this class and keeps this correct under WalkForwardBacktestHarness replay,
        // which calls setNowSupplier() but would otherwise never affect this specific check.
        if (barEnd.isAfter(nowSupplier.get().toInstant())) {
            last--;
        }
        if (last < 1) return 0.0;
        int from = Math.max(0, last - VOLUME_LOOKBACK);
        double avg = bars.subList(from, last).stream()
            .mapToLong(Bar::volume)
            .average()
            .orElse(0.0);
        if (avg <= 0) return 0.0;
        return bars.get(last).volume() / avg;
    }

    /**
     * Scalp entry windows:
     *   Morning   09:45–11:30 — primary momentum window
     *   Midday    11:30–13:00 — trend continuation in active markets
     *   Afternoon 14:00–15:00 — second momentum burst before close
     */
    boolean isInScalpWindow() {
        LocalTime t = nowSupplier.get().toLocalTime();
        boolean morning   = !t.isBefore(LocalTime.of(9,  45)) && t.isBefore(LocalTime.of(11, 30));
        boolean midday    = !t.isBefore(LocalTime.of(11, 30)) && t.isBefore(LocalTime.of(13,  0));
        boolean afternoon = !t.isBefore(LocalTime.of(14,  0)) && t.isBefore(LocalTime.of(15,  0));
        return morning || midday || afternoon;
    }

    private void resetDailyCounterIfNeeded() {
        LocalDate today = nowSupplier.get().toLocalDate();
        if (!today.equals(lastCounterDate)) {
            dailyScalpCount.set(0);
            lastCounterDate = today;
        }
    }

    /** Visible for testing — injects a fixed clock so time-window checks are deterministic. */
    void setNowSupplier(Supplier<ZonedDateTime> supplier) { this.nowSupplier = supplier; }

    /**
     * BUG FIX (2026-09-20): this and cooldownMinutesLeft() used real System.currentTimeMillis()
     * instead of nowSupplier, unlike every other time check in this class. Harmless live (the
     * default nowSupplier IS the real clock), but broke backtesting: a fast walk-forward replay
     * compresses many simulated days into real seconds, so real elapsed time between two
     * simulated entries is ~0 — every symbol looked permanently "on cooldown" after its first
     * scalp entry for the rest of any backtest run. Confirmed empirically: identical backtest
     * requests returned different scalp trade counts run-to-run purely from real-time drift.
     */
    /**
     * Floors the stop/target at a multiple of the symbol's own recent median 15-min bar range,
     * instead of always using the flat config percentages. See Config's Javadoc comment on
     * SCALP_VOLATILITY_AWARE_STOP_ENABLED for why: the flat stop sits inside ordinary noise for
     * most scalp-eligible symbols. No-op (returns the flat config values unchanged) when the
     * feature flag is off, when there isn't enough bar history, or when the symbol's own noise is
     * already narrower than the flat stop (the common case for calm names — don't widen what
     * doesn't need it).
     * @return [stopLossPercent, takeProfitPercent]
     */
    /** Package-visible (not private) so tests can exercise it directly. */
    double[] effectiveStopAndTarget(String symbol, List<Bar> bars) {
        double flatSl = config.getScalpStopLossPercent();
        double flatTp = config.getScalpTakeProfitPercent();
        if (!config.isScalpVolatilityAwareStopEnabled()) {
            return new double[]{flatSl, flatTp};
        }
        Double medianRangePct = medianBarRangePct(bars, config.getScalpVolatilityStopLookbackBars());
        if (medianRangePct == null) {
            return new double[]{flatSl, flatTp};
        }
        double floorSl = medianRangePct * config.getScalpVolatilityStopMultiplier();
        if (floorSl <= flatSl) {
            return new double[]{flatSl, flatTp}; // this symbol's noise already fits inside the flat stop
        }
        double rrRatio = flatTp / flatSl;
        double widenedSl = floorSl;
        double widenedTp = floorSl * rrRatio;
        logger.info("Scalp {}: widened stop {}% -> {}% (median 15m bar range {}%, {}x floor) [TP {}% -> {}%]",
            symbol, String.format("%.2f", flatSl), String.format("%.2f", widenedSl),
            String.format("%.2f", medianRangePct), config.getScalpVolatilityStopMultiplier(),
            String.format("%.2f", flatTp), String.format("%.2f", widenedTp));
        return new double[]{widenedSl, widenedTp};
    }

    /**
     * Median (high-low)/close percent range over the last {@code lookback} bars. Shared by
     * {@link #effectiveStopAndTarget} and the noise filter above. Null (fails safe to "do
     * nothing" for both callers) when there isn't enough history.
     */
    Double medianBarRangePct(List<Bar> bars, int lookback) {
        if (bars.size() < lookback + 1) {
            return null;
        }
        var recent = bars.subList(bars.size() - lookback, bars.size());
        double[] ranges = recent.stream()
            .filter(b -> b.close() > 0)
            .mapToDouble(b -> (b.high() - b.low()) / b.close() * 100.0)
            .sorted().toArray();
        if (ranges.length == 0) {
            return null;
        }
        return ranges.length % 2 == 1
            ? ranges[ranges.length / 2]
            : (ranges[ranges.length / 2 - 1] + ranges[ranges.length / 2]) / 2.0;
    }

    private boolean isOnCooldown(String symbol) {
        return cooldownMinutesLeft(symbol) > 0.0;
    }

    private double cooldownMinutesLeft(String symbol) {
        long now = nowSupplier.get().toInstant().toEpochMilli();
        double left = 0.0;
        Long entry = lastScalpEntryMs.get(symbol);
        if (entry != null) left = Math.max(left, (SYMBOL_COOLDOWN_MS - (now - entry)) / 60_000.0);
        Long attempt = lastScalpAttemptMs.get(symbol);
        if (attempt != null) left = Math.max(left, (ATTEMPT_THROTTLE_MS - (now - attempt)) / 60_000.0);
        return Math.max(0.0, left);
    }

    /**
     * Record that a scalp entry from {@link #evaluate} was actually executed: consume one daily slot
     * and start the 45-min per-symbol cooldown. The caller invokes this only after its order went
     * through, so signals dropped by downstream gates never burn capacity.
     */
    public void commitEntry(String symbol) {
        resetDailyCounterIfNeeded();
        int count = dailyScalpCount.incrementAndGet();
        lastScalpEntryMs.put(symbol, nowSupplier.get().toInstant().toEpochMilli());
        lastScalpAttemptMs.remove(symbol);
        logger.info("Scalp {}: entry committed [{}/{} today]", symbol, count, config.getScalpMaxDailyTrades());
    }

    /** Visible for testing. */
    int getDailyScalpCount() { return dailyScalpCount.get(); }

    /** Visible for testing — allows injecting a known count. */
    void setDailyScalpCount(int count, LocalDate date) {
        dailyScalpCount.set(count);
        lastCounterDate = date;
    }

    /** Visible for testing — clear per-symbol cooldown so tests can fire multiple entries. */
    static void clearCooldown(String symbol) { lastScalpEntryMs.remove(symbol); lastScalpAttemptMs.remove(symbol); }

    /** Visible for testing — inject a last-entry timestamp to simulate an active cooldown. */
    static void setCooldown(String symbol, long epochMs) { lastScalpEntryMs.put(symbol, epochMs); }

    /**
     * Clears ALL static state (daily count, every symbol's cooldown). dailyScalpCount/
     * lastScalpEntryMs/lastCounterDate are static by design for live trading (shared across
     * every ScalpStrategy instance in the process, matching the single-Alpaca-instance
     * deployment), but that means separate backtest runs in the same JVM otherwise leak state
     * into each other — a scalp entry recorded in one walk-forward request could artificially
     * cooldown-block a symbol in a completely unrelated later request. Call this before each
     * isolated backtest run. No effect on live trading (never called from the live path).
     */
    public static void resetStaticStateForBacktest() {
        dailyScalpCount.set(0);
        lastCounterDate = null;
        lastScalpEntryMs.clear();
        lastScalpAttemptMs.clear();
    }
}
