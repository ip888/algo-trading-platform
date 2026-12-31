package com.trading.analysis;

import com.trading.api.model.Bar;
import com.trading.api.model.LiveBarQuality;
import com.trading.api.BrokerClient;
import com.trading.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Advanced market regime detection using multiple factors:
 * - Trend analysis (50/200 MA crossover)
 * - Volume analysis
 * - Breadth indicators
 * - Sector rotation
 * 
 * Replaces simple VIX threshold with comprehensive regime classification.
 */
public class MarketRegimeDetector {
    private static final Logger logger = LoggerFactory.getLogger(MarketRegimeDetector.class);

    private final BrokerClient client;
    private final Config config;
    private final MarketAnalyzer marketAnalyzer;
    private final RegimeClassifierClient sidecarClient;

    // Cache for regime detection (expensive operation)
    private MarketRegimeAnalysis cachedRegime;
    private Instant lastUpdate;
    private Bar volatilityBar;
    private List<Bar> spyDaily = List.of();
    private boolean spyStress;
    private boolean invalidVolatilityInput;
    private Instant lastOpeningRetry;
    private String volatilityDetail;

    /** Fixed code for this exact scan only. Never reuse across a later quote refresh. */
    public synchronized String volatilityDetail(MarketRegimeAnalysis scan) {
        return scan != null && scan == cachedRegime ? volatilityDetail : null;
    }
    // Numeric fallback for existing sizing consumers. Never compare it to index thresholds.
    private static final double FALLBACK_VIX = 20.0;
    private static final Duration QUOTE_TTL = Duration.ofMinutes(1);
    // Coalesce an outage within a scan, but let the next scan see a recovered feed.
    private static final Duration RETRY_AFTER = Duration.ofSeconds(10);
    private final Duration cacheExpiry;

    // Overridable clock — replaced by the backtest harness so cache staleness is judged
    // against simulated time, not real wall-clock time (which barely moves during a fast
    // replay loop and would either never expire the cache or thrash it every call).
    // Default behavior (real wall clock) is unchanged for live trading.
    private java.util.function.Supplier<Instant> nowSupplier = Instant::now;

    /** Visible for the backtest harness — injects a fixed/moving clock instead of the real one. */
    public synchronized void setNowSupplier(java.util.function.Supplier<Instant> supplier) {
        this.nowSupplier = Objects.requireNonNull(supplier);
        cachedRegime = null;
        lastOpeningRetry = null;
        lastUpdate = null;
        spyDaily = List.of();
        volatilityBar = null;
    }

    public MarketRegimeDetector(BrokerClient client, Config config, MarketAnalyzer marketAnalyzer) {
        this(client, config, marketAnalyzer, new RegimeClassifierClient());
    }

    MarketRegimeDetector(BrokerClient client, Config config, MarketAnalyzer marketAnalyzer,
                         RegimeClassifierClient sidecarClient) {
        this.client = client;
        this.config = config;
        this.marketAnalyzer = marketAnalyzer;
        this.cacheExpiry = Duration.ofMinutes(config.getRegimeUpdateIntervalMinutes());
        this.sidecarClient = sidecarClient;

        logger.info("MarketRegimeDetector initialized with {}min cache",
            config.getRegimeUpdateIntervalMinutes());
    }
    
    /**
     * Market regime classifications
     */
    public enum MarketRegime {
        STRONG_BULL,      // Uptrend + high volume + breadth
        WEAK_BULL,        // Uptrend + low volume/breadth
        STRONG_BEAR,      // Downtrend + high volume + breadth
        WEAK_BEAR,        // Downtrend + low volume/breadth
        RANGE_BOUND,      // Sideways + low volatility
        HIGH_VOLATILITY   // Choppy + high VIX
    }
    
    public enum VolatilitySource { VIX, VIXY_PROXY, SPY_REALIZED, UNAVAILABLE }

    /**
     * Complete regime analysis with confidence
     */
    public record MarketRegimeAnalysis(
        MarketRegime regime,
        double confidence,
        TrendAnalysis trend,
        VolumeAnalysis volume,
        BreadthAnalysis breadth,
        double vix,
        Instant timestamp,
        VolatilitySource volatilitySource
    ) {
        public MarketRegimeAnalysis(MarketRegime regime, double confidence, TrendAnalysis trend,
                                    VolumeAnalysis volume, BreadthAnalysis breadth, double vix, Instant timestamp) {
            this(regime, confidence, trend, volume, breadth, vix, timestamp,
                 Double.isFinite(vix) && vix > 0 ? VolatilitySource.VIX : VolatilitySource.UNAVAILABLE);
        }

        public boolean dataAvailable() {
            return volatilitySource != null && volatilitySource != VolatilitySource.UNAVAILABLE
                && hasDailyFactors();
        }

        /** Fixed, anonymous reason for an unknown scan, independent of any BUY signal. */
        public String missingInputCode() {
            if (volatilitySource == null || volatilitySource == VolatilitySource.UNAVAILABLE) {
                return hasDailyFactors() ? "REGIME_NO_VOLATILITY" : "REGIME_NO_INPUTS";
            }
            return hasDailyFactors() ? "REGIME_INVALID_INPUT" : "REGIME_NO_DAILY_FACTORS";
        }

        private boolean hasDailyFactors() {
            return trend != null && volume != null && breadth != null
                && trend.currentPrice > 0 && Double.isFinite(trend.currentPrice)
                && trend.ma50 > 0 && Double.isFinite(trend.ma50)
                && trend.ma200 > 0 && Double.isFinite(trend.ma200)
                && volume.avgVolume > 0 && Double.isFinite(volume.volumeRatio)
                && Double.isFinite(breadth.strength)
                && breadth.advancingStocks + breadth.decliningStocks > 0;
        }

        public String getSummary() {
            return String.format("%s (%.0f%% confidence) - Trend: %s, Volume: %s, Breadth: %.0f%%, Volatility: %s",
                regime, confidence * 100, trend.direction, volume.trend, breadth.strength * 100, volatilitySource);
        }
    }
    
    /**
     * Trend analysis using moving averages
     */
    public record TrendAnalysis(
        TrendDirection direction,
        double strength,
        double ma50,
        double ma200,
        double currentPrice,
        boolean goldenCross,
        boolean deathCross
    ) {}
    
    public enum TrendDirection {
        STRONG_UP, WEAK_UP, NEUTRAL, WEAK_DOWN, STRONG_DOWN
    }
    
    /**
     * Volume analysis
     */
    public record VolumeAnalysis(
        VolumeTrend trend,
        double currentVolume,
        double avgVolume,
        double volumeRatio
    ) {}
    
    public enum VolumeTrend {
        INCREASING, STABLE, DECREASING
    }
    
    /**
     * Breadth analysis (market participation)
     */
    public record BreadthAnalysis(
        double strength,  // 0.0 to 1.0
        int advancingStocks,
        int decliningStocks,
        double advanceDeclineRatio
    ) {}
    
    /**
     * Daily factors remain on the configured interval. Only the latest volatility
     * quote is polled once a minute, on demand. Never reuse a quote past its own
     * freshness limit or use a cached future observation after a replay rewind.
     */
    public synchronized MarketRegimeAnalysis getCurrentRegime() {
        Instant now = nowSupplier.get();
        boolean cached = cachedRegime != null && !now.isBefore(cachedRegime.timestamp)
            && lastUpdate != null && now.isBefore(lastUpdate.plus(cacheExpiry));
        if (cached && now.isBefore(cachedRegime.timestamp.plus(
                cachedRegime.dataAvailable() ? QUOTE_TTL : RETRY_AFTER))
                && (cachedRegime.dataAvailable() || invalidVolatilityInput
                    || cachedRegime.timestamp.getEpochSecond() / 60 == now.getEpochSecond() / 60)
                && (cachedRegime.volatilitySource != VolatilitySource.SPY_REALIZED
                        || SpyVolatility.current(volatilityBar, now))
                && (volatilityBar == null || LiveBarQuality.assess(volatilityBar, now) == LiveBarQuality.FRESH)) {
            return cachedRegime;
        }

        boolean refreshDaily = !cached || !cachedRegime.hasDailyFactors()
                || !lastUpdate.atZone(java.time.ZoneId.of("America/New_York")).toLocalDate()
                    .equals(now.atZone(java.time.ZoneId.of("America/New_York")).toLocalDate());
        volatilityDetail = null;
        cachedRegime = detectRegime(now, refreshDaily);
        if (refreshDaily) {
            lastUpdate = now;
            logger.info("🎯 Market Regime: {}", cachedRegime.getSummary());
        }
        return cachedRegime;
    }

    /** Allow one new observation before strategy selection, never replay a BUY.
     * Respect the normal outage throttle and do not retry corrupt input or missing daily factors. */
    public synchronized MarketRegimeAnalysis beforeSelection(MarketRegimeAnalysis initial) {
        if (initial == null || initial != cachedRegime || invalidVolatilityInput
                || Thread.currentThread().isInterrupted()
                || !"REGIME_NO_VOLATILITY".equals(initial.missingInputCode())) return initial;
        var current = getCurrentRegime();
        // While the first 11 SPY minutes are forming, a proxy bar can arrive
        // during the account read. The ordinary negative cache can hide it.
        // Retry at most once per minute, before any entry signal exists.
        var now = nowSupplier.get();
        if (current == initial && "VOL_OUTSIDE_WINDOW".equals(volatilityDetail)
                && now.atZone(java.time.ZoneId.of("America/New_York")).toLocalTime()
                        .compareTo(java.time.LocalTime.of(9, 30)) >= 0
                && !SpyVolatility.inWindow(now)
                && now.isAfter(initial.timestamp()) && now.isBefore(initial.timestamp().plus(RETRY_AFTER))
                && (lastOpeningRetry == null || !now.isBefore(lastOpeningRetry.plusSeconds(60)))) {
            lastOpeningRetry = now;
            volatilityDetail = null;
            current = cachedRegime = detectRegime(now, false);
        }
        if (current != initial && current.dataAvailable() && volatilityDetail == null)
            volatilityDetail = "VOL_SCAN_RECOVERED";
        return current;
    }

    private MarketRegimeAnalysis detectRegime(Instant now, boolean refreshDaily) {
        try {
            // One completed SPY snapshot for all daily factors and the realized-risk screen.
            List<Bar> daily = refreshDaily ? DecisionCycle.completed(client.getMarketHistory("SPY",
                    Math.max(config.getRegimeMALong()+10, config.getRegimeVolumePeriod()+2)), "1Day", now)
                    : List.of();
            if (refreshDaily) spyDaily = SpyVolatility.completedHistory(daily, now);
            TrendAnalysis trend = refreshDaily ? analyzeTrend(daily) : cachedRegime.trend;
            VolumeAnalysis volume = refreshDaily ? analyzeVolume(daily) : cachedRegime.volume;
            BreadthAnalysis breadth = refreshDaily ? analyzeBreadth(daily, now) : cachedRegime.breadth;

            VolatilitySource source = refreshVolatility(now);
            // Only the index can satisfy absolute VIX thresholds. The ETF price
            // depends on futures rolls and splits and cannot stand in for it.
            double vix = source == VolatilitySource.VIX ? volatilityBar.close() : Double.NaN;
            MarketRegime regime = source == VolatilitySource.SPY_REALIZED && spyStress
                    ? MarketRegime.HIGH_VOLATILITY : classifyRegime(trend, volume, breadth, vix);
            double confidence = calculateConfidence(trend, volume, breadth, vix, regime);
            // ── ML sidecar overlay ────────────────────────────────────────────
            // Consult the Python RandomForest sidecar trained on trade history.
            // Agreement boosts confidence; disagreement is logged but rule-based wins.
            try {
                double breadthFraction = breadth.strength();
                var sidecar = source == VolatilitySource.VIX && refreshDaily
                    ? sidecarClient.classify(vix, breadthFraction) : null;
                if (!refreshDaily && source == VolatilitySource.VIX
                        && cachedRegime.volatilitySource == source && cachedRegime.regime == regime
                        && cachedRegime.vix == vix) {
                    confidence = cachedRegime.confidence;
                }
                if (sidecar != null) {
                    if (sidecar.modelTrades() < 30) {
                        // Fallback mode: model has not seen enough data to be informative.
                        // A 50% fallback confidence blended in would drag rule-based confidence
                        // below the gate even when the rule-based signal is clear (observed Jul 29 2026).
                        logger.debug("ML sidecar in fallback ({} trades < 30) — skipping confidence blend",
                            sidecar.modelTrades());
                    } else if (sidecar.regime().equals(regime.name())) {
                        // Models agree — blend confidence upward (cap at 0.95)
                        double boosted = Math.min(0.95, confidence + (sidecar.confidence() - confidence) * 0.3);
                        logger.debug("ML sidecar agrees: {} ({} trades, conf {}→{})",
                            regime, sidecar.modelTrades(),
                            String.format("%.2f", confidence), String.format("%.2f", boosted));
                        confidence = boosted;
                    } else {
                        // Models disagree — log for monitoring, rule-based wins
                        logger.info("ML sidecar disagrees: rule={} ml={} (conf={}, {} trades) — keeping rule-based",
                            regime, sidecar.regime(), String.format("%.2f", sidecar.confidence()), sidecar.modelTrades());
                    }
                }
            } catch (Exception sidecarEx) {
                logger.debug("Sidecar overlay skipped: {}", sidecarEx.getMessage());
            }

            return new MarketRegimeAnalysis(
                regime, confidence, trend, volume, breadth, Double.isFinite(vix) ? vix : FALLBACK_VIX, now, source
            );
            
        } catch (Exception e) {
            logger.error("Failed to detect market regime", e);
            volatilityBar = null;
            return new MarketRegimeAnalysis(
                MarketRegime.RANGE_BOUND, 0.5,
                new TrendAnalysis(TrendDirection.NEUTRAL, 0.5, 0, 0, 0, false, false),
                new VolumeAnalysis(VolumeTrend.STABLE, 0, 0, 1.0),
                new BreadthAnalysis(0.5, 0, 0, 1.0),
                FALLBACK_VIX, now, VolatilitySource.UNAVAILABLE
            );
        }
    }
    
    /**
     * Analyze trend using 50/200 day moving averages
     */
    private TrendAnalysis analyzeTrend(List<Bar> bars) {
        int shortPeriod = config.getRegimeMAShort();
        int longPeriod = config.getRegimeMALong();
        if (shortPeriod <= 0 || longPeriod <= shortPeriod || bars.size() < longPeriod
                || bars.stream().anyMatch(b -> !Double.isFinite(b.close()) || b.close() <= 0)) {
            logger.warn("Insufficient bars for MA calculation: {} (need {})", bars.size(), longPeriod);
            return new TrendAnalysis(TrendDirection.NEUTRAL, 0.5, 0, 0, 0, false, false);
        }
        
        // Calculate MAs
        double ma50 = calculateMA(bars, shortPeriod);
        double ma200 = calculateMA(bars, longPeriod);
        double currentPrice = bars.get(bars.size() - 1).close();
        
        // Detect crossovers
        double prevMA50 = calculateMA(bars.subList(0, bars.size() - 1), shortPeriod);
        double prevMA200 = calculateMA(bars.subList(0, bars.size() - 1), longPeriod);
        
        boolean goldenCross = bars.size() > longPeriod && ma50 > ma200 && prevMA50 <= prevMA200;
        boolean deathCross = bars.size() > longPeriod && ma50 < ma200 && prevMA50 >= prevMA200;
        
        // Determine trend direction and strength
        TrendDirection direction;
        double strength;
        
        if (currentPrice > ma50 && ma50 > ma200) {
            // Strong uptrend
            double priceAboveMA = (currentPrice - ma50) / ma50;
            strength = Math.min(1.0, priceAboveMA * 10); // Scale to 0-1
            direction = strength > 0.5 ? TrendDirection.STRONG_UP : TrendDirection.WEAK_UP;
        } else if (currentPrice < ma50 && ma50 < ma200) {
            // Strong downtrend
            double priceBelowMA = (ma50 - currentPrice) / ma50;
            strength = Math.min(1.0, priceBelowMA * 10);
            direction = strength > 0.5 ? TrendDirection.STRONG_DOWN : TrendDirection.WEAK_DOWN;
        } else if (currentPrice > ma50 && ma50 < ma200) {
            // Weak uptrend (price above short MA but below long MA)
            direction = TrendDirection.WEAK_UP;
            strength = 0.4;
        } else if (currentPrice < ma50 && ma50 > ma200) {
            // Weak downtrend
            direction = TrendDirection.WEAK_DOWN;
            strength = 0.4;
        } else {
            // Neutral/choppy
            direction = TrendDirection.NEUTRAL;
            strength = 0.3;
        }
        
        logger.debug("Trend: {} (strength: {}%), MA50: {}, MA200: {}, Price: {}",
            direction, String.format("%.1f", strength * 100), String.format("%.2f", ma50), String.format("%.2f", ma200), String.format("%.2f", currentPrice));
        
        return new TrendAnalysis(direction, strength, ma50, ma200, currentPrice, goldenCross, deathCross);
    }
    
    /**
     * Analyze volume trends
     */
    private VolumeAnalysis analyzeVolume(List<Bar> bars) {
        int period = config.getRegimeVolumePeriod();
        int last = bars.size()-1;
        if (period < 1 || last < period || bars.get(last).volume() <= 0)
            return new VolumeAnalysis(VolumeTrend.STABLE, 0, 0, 1.0);
        // Compare the latest settled volume with the immediately preceding N sessions.
        var window = bars.subList(last-period,last);
        if (window.stream().anyMatch(b -> b.volume() <= 0))
            return new VolumeAnalysis(VolumeTrend.STABLE, 0, 0, 1.0);
        double avgVolume = window.stream().mapToDouble(Bar::volume).average().orElseThrow();
        double currentVolume = bars.get(last).volume();
        double volumeRatio = currentVolume / avgVolume;
        
        // Determine trend
        VolumeTrend trend;
        if (volumeRatio > 1.2) {
            trend = VolumeTrend.INCREASING;
        } else if (volumeRatio < 0.8) {
            trend = VolumeTrend.DECREASING;
        } else {
            trend = VolumeTrend.STABLE;
        }
        
        logger.debug("Volume: {} (ratio: {}x avg)", trend, String.format("%.2f", volumeRatio));
        
        return new VolumeAnalysis(trend, currentVolume, avgVolume, volumeRatio);
    }
    
    /**
     * Analyze market breadth using 5-day price trend across a broader symbol set.
     *
     * Previous approach used intraday changePercent (close vs open of latest bar), which
     * collapsed to 0% on gap-down opens even in healthy bull markets — the symbols spent the
     * day recovering above their opens but had already been counted as "declining" at open.
     *
     * New approach: fetch 6 daily bars, compare close[today] vs close[5 days ago].
     * A symbol is "advancing" if it is up over the past week. This is a trend signal, not
     * a single-day noise check, and it's immune to stale intraday quotes from the IEX feed.
     */
    private BreadthAnalysis analyzeBreadth(List<Bar> daily, Instant now) {
        if (daily.size() < 6) return new BreadthAnalysis(.5,0,0,.5);
        var reference = daily.subList(daily.size()-6, daily.size());
        var et = java.time.ZoneId.of("America/New_York");
        // 8 independent SPDR sector ETFs — truly cross-sector breadth.
        // SPY/QQQ/IWM/DIA removed: all are broad-market and move identically, so 4/8 "advancing"
        // when they all rise was guaranteed regardless of real sector divergence. With independent
        // sectors (tech/financials/energy/healthcare/industrials/comms/utilities/materials), a 62%
        // reading means 5 genuinely different areas of the economy are trending up.
        var symbols = List.of("XLK", "XLF", "XLE", "XLV", "XLI", "XLC", "XLU", "XLB");
        int advancing = 0;
        int declining = 0;
        int unchanged = 0;

        for (String sym : symbols) {
            try {
                var bars = DecisionCycle.completed(client.getMarketHistory(sym, 8), "1Day", now);
                if (bars.size() < 6) continue;
                var window = bars.subList(bars.size()-6,bars.size());
                boolean sameSessions = true;
                for (int i=0;i<6;i++) {
                    if (!window.get(i).timestamp().atZone(et).toLocalDate()
                            .equals(reference.get(i).timestamp().atZone(et).toLocalDate())) sameSessions = false;
                }
                if (!sameSessions) continue;
                double recent = window.getLast().close();
                double older = window.getFirst().close();
                if (!Double.isFinite(recent) || !Double.isFinite(older) || recent <= 0 || older <= 0) continue;
                if (recent > older) advancing++;
                else if (recent < older) declining++;
                else unchanged++;
            } catch (Exception e) {
                logger.debug("Breadth fetch failed for {}: {}", sym, e.getMessage());
            }
        }

        int total = advancing + declining + unchanged;
        double adRatio  = total > 0 ? (advancing + 0.5 * unchanged) / total : 0.5;
        double strength = adRatio;

        logger.debug("Breadth: {}% (A/D: {}/{})", String.format("%.0f", strength * 100), advancing, declining);
        return new BreadthAnalysis(strength, advancing, declining, adRatio);
    }
    
    private VolatilitySource refreshVolatility(Instant now) {
        spyStress = invalidVolatilityInput = false;
        volatilityBar = latestFreshBar("VIX", now);
        if (volatilityBar != null) return VolatilitySource.VIX;
        volatilityBar = freshProxy(now);
        if (volatilityBar != null) return VolatilitySource.VIXY_PROXY;
        if (invalidVolatilityInput || Thread.currentThread().isInterrupted()) {
            volatilityDetail = "VOL_INPUT_INVALID";
            return VolatilitySource.UNAVAILABLE;
        }
        Instant start = nowSupplier.get();
        if (start.isBefore(now) || !SpyVolatility.validHistory(spyDaily, start)) {
            volatilityDetail = "VOL_HISTORY_UNAVAILABLE";
            return VolatilitySource.UNAVAILABLE;
        }
        if (!SpyVolatility.inWindow(start)) {
            volatilityDetail = "VOL_OUTSIDE_WINDOW";
            return VolatilitySource.UNAVAILABLE;
        }
        try {
            // The factors, proxy and minute window are separate requests. Use the
            // receipt clock, never a snapshot of time taken before those requests.
            var minutes = client.getBars("SPY", "1Min", SpyVolatility.REQUEST);
            Instant received = nowSupplier.get();
            if (received.isBefore(start) || Thread.currentThread().isInterrupted()) return VolatilitySource.UNAVAILABLE;
            var reading = SpyVolatility.assess(spyDaily, minutes, received);
            if (reading == null && SpyVolatility.oneMinuteBehind(spyDaily, minutes, received)) {
                // One full-window reread, same feed. No synthetic bars, stitching or stale prices.
                var retry = client.getBars("SPY", "1Min", SpyVolatility.REQUEST);
                Instant after = nowSupplier.get();
                if (!after.isBefore(received)) reading = SpyVolatility.assess(spyDaily, retry, after);
                if (reading != null) volatilityDetail = "VOL_WINDOW_RECOVERED";
            }
            if (reading != null && !Thread.currentThread().isInterrupted()
                    && SpyVolatility.current(reading.last(), nowSupplier.get())) {
                volatilityBar = reading.last();
                spyStress = reading.stressed();
                return VolatilitySource.SPY_REALIZED;
            }
            volatilityDetail = "VOL_WINDOW_INCOMPLETE";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            volatilityDetail = "VOL_READ_FAILED";
        } catch (Exception unavailable) {
            volatilityDetail = "VOL_READ_FAILED";
            logger.debug("Realized volatility unavailable");
        }
        return VolatilitySource.UNAVAILABLE;
    }

    private Bar freshProxy(Instant now) {
        try {
            var latest = client.getLatestBar("VIXY").orElse(null);
            var asOf = nowSupplier.get();
            var quality = LiveBarQuality.assess(latest, asOf);
            if (quality == LiveBarQuality.FRESH && LiveBarQuality.completedMinute(List.of(latest), asOf) != null)
                return latest;
            if (quality != LiveBarQuality.MISSING && quality != LiveBarQuality.STALE
                    && !(quality == LiveBarQuality.FRESH && SpyVolatility.valid(latest)
                        && latest.timestamp().equals(asOf.truncatedTo(java.time.temporal.ChronoUnit.MINUTES)))) {
                invalidVolatilityInput = true;
                return null;
            }
            var bars = client.getBars("VIXY", "1Min", 2);
            var received = nowSupplier.get();
            if (bars == null || bars.isEmpty()) return null;
            if (received.isBefore(now) || bars.size() > 2 || bars.stream().anyMatch(b ->
                    !SpyVolatility.valid(b) || b.timestamp().isAfter(received)
                    || !b.timestamp().equals(b.timestamp().truncatedTo(java.time.temporal.ChronoUnit.MINUTES)))) {
                invalidVolatilityInput = true;
                return null;
            }
            var closed = DecisionCycle.completed(bars, "1Min", received);
            if (closed.isEmpty()) return null;
            var completed = LiveBarQuality.completedMinute(List.of(closed.getLast()), received);
            if (completed != null) volatilityDetail = "VOL_PROXY_RECOVERED";
            return completed;
        } catch (IllegalArgumentException malformed) {
            invalidVolatilityInput = true;
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception unavailable) {
            logger.debug("Volatility proxy unavailable");
            return null;
        }
    }

    private Bar latestFreshBar(String symbol, Instant now) {
        try {
            var bar = client.getLatestBar(symbol).orElse(null);
            var quality = LiveBarQuality.assess(bar, now);
            if (quality == LiveBarQuality.FRESH) return bar;
            invalidVolatilityInput = quality != LiveBarQuality.MISSING && quality != LiveBarQuality.STALE;
            return null;
        } catch (Exception e) {
            logger.debug("Volatility bar unavailable for {}", symbol);
            return null;
        }
    }

    /**
     * Classify regime based on all factors
     */
    private MarketRegime classifyRegime(TrendAnalysis trend, VolumeAnalysis volume, 
                                       BreadthAnalysis breadth, double vix) {
        
        // High volatility regime (VIX > 30)
        if (vix > 30) {
            return MarketRegime.HIGH_VOLATILITY;
        }
        
        // Range bound (neutral trend + low volatility)
        if (trend.direction == TrendDirection.NEUTRAL && vix < 15) {
            return MarketRegime.RANGE_BOUND;
        }
        
        // Bullish regimes
        if (trend.direction == TrendDirection.STRONG_UP || trend.direction == TrendDirection.WEAK_UP) {
            // Strong bull: good volume + breadth
            if (volume.trend == VolumeTrend.INCREASING && breadth.strength > 0.6) {
                return MarketRegime.STRONG_BULL;
            }
            // Weak bull: poor volume or breadth
            return MarketRegime.WEAK_BULL;
        }
        
        // Bearish regimes
        if (trend.direction == TrendDirection.STRONG_DOWN || trend.direction == TrendDirection.WEAK_DOWN) {
            // Strong bear: high volume + weak breadth + elevated VIX — confirmed crash/correction.
            // VIX < 20 with a downtrend = sector rotation or consolidation, NOT a real bear market.
            // Inverse ETF entries (SQQQ, SH, etc.) are only triggered by STRONG_BEAR, so this gate
            // prevents the bot from buying inverse ETFs during low-volatility pullbacks.
            if (volume.trend == VolumeTrend.INCREASING && breadth.strength < 0.4 && vix >= 20) {
                return MarketRegime.STRONG_BEAR;
            }
            // VIX < 14 = extreme market calm — no bear market is possible at this volatility level.
            // Weak breadth at VIX < 14 is sector rotation or holiday churn, not a real decline.
            // WEAK_BEAR at VIX 12-13 blocks all strategies and produces 0 trades all day
            // (observed Jul 22, Jul 27 2026). Reclassify to RANGE_BOUND so mean-reversion fires.
            if (vix < 14.0) {
                return MarketRegime.RANGE_BOUND;
            }
            // Downgrade to RANGE_BOUND only if a CLEAR MAJORITY of sectors are still advancing.
            // 35% was too loose: 3 of 8 sectors advancing (38%) was treated as "sideways" even
            // though 5 sectors were declining — causing RANGE_BOUND entries in a falling market
            // (IWM -0.75% on Jul 20 2026, AAPL mean-reversion entry same day).
            // 50% requires at least 4 of 8 sectors advancing before we call it sideways rather
            // than bearish. Below 50% = more sectors falling than rising = WEAK_BEAR.
            if (breadth.strength > 0.50 && vix < 20) {
                return MarketRegime.RANGE_BOUND;
            }
            // Genuine weak bear: downtrend with most sectors falling AND VIX 14-20
            return MarketRegime.WEAK_BEAR;
        }
        
        // Default to range bound
        return MarketRegime.RANGE_BOUND;
    }
    
    /**
     * Calculate confidence based on factor agreement
     */
    private double calculateConfidence(TrendAnalysis trend, VolumeAnalysis volume,
                                      BreadthAnalysis breadth, double vix, MarketRegime regime) {
        
        double confidence = 0.5; // Base confidence
        
        // Increase confidence for strong trend
        confidence += trend.strength * 0.3;
        
        // Increase confidence for volume confirmation
        if ((regime == MarketRegime.STRONG_BULL || regime == MarketRegime.STRONG_BEAR) &&
            volume.trend == VolumeTrend.INCREASING) {
            confidence += 0.1;
        }
        
        // Increase confidence for breadth alignment (STRONG regimes)
        if (regime == MarketRegime.STRONG_BULL && breadth.strength > 0.6) {
            confidence += 0.1;
        } else if (regime == MarketRegime.STRONG_BEAR && breadth.strength < 0.4) {
            confidence += 0.1;
        }

        // Decrease confidence for conflicting signals (STRONG regimes)
        if (regime == MarketRegime.STRONG_BULL && breadth.strength < 0.5) {
            confidence -= 0.1;
        } else if (regime == MarketRegime.STRONG_BEAR && breadth.strength > 0.5) {
            confidence -= 0.1;
        }

        // WEAK regimes: breadth must confirm the trend direction to pass the confidence gate.
        // Without this, WEAK_BULL tops out at ~52% confidence (base 0.5 + weak trend 0.3×0.07)
        // and always falls back to RANGE_BOUND regardless of how clear the breadth signal is.
        if (regime == MarketRegime.WEAK_BULL) {
            if (breadth.strength > 0.55) {
                confidence += 0.10; // majority of sectors advancing — confirms weak bull
            } else if (breadth.strength < 0.45) {
                confidence -= 0.05; // breadth contradicts the uptrend
            }
        } else if (regime == MarketRegime.WEAK_BEAR) {
            if (breadth.strength < 0.45) {
                confidence += 0.10; // majority of sectors declining — confirms weak bear
            } else if (breadth.strength > 0.55) {
                confidence -= 0.05; // breadth contradicts the downtrend
            }
        }

        return Math.max(0.3, Math.min(1.0, confidence));
    }
    
    /**
     * Calculate simple moving average
     */
    private double calculateMA(List<com.trading.api.model.Bar> bars, int period) {
        if (bars.size() < period) {
            return 0;
        }
        
        return bars.stream()
            .skip(Math.max(0, bars.size() - period))
            .mapToDouble(bar -> bar.close())
            .average()
            .orElse(0);
    }
}
