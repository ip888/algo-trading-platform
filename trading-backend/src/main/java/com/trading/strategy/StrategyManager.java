package com.trading.strategy;

import com.trading.analysis.DecisionCycle;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.analysis.EntryRegimePolicy;
import com.trading.analysis.MultiTimeframeAnalyzer;
import com.trading.analysis.MultiTimeframeAnalyzer.MultiTimeframeAnalysis;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Manages dynamic strategy switching based on market regime detection.
 * Maps market regimes to optimal trading strategies.
 */
public final class StrategyManager {
    private static final Logger logger = LoggerFactory.getLogger(StrategyManager.class);
    private static final double VOLATILITY_THRESHOLD = 0.015; // 1.5%
    
    // Momentum assets loaded from config (MOMENTUM_ASSETS key), with hardcoded fallback.
    // Use config to tune without redeploying.
    private final java.util.Set<String> momentumAssets;
    // Inverse/short ETFs (SH, PSQ, RWM, DOG, SQQQ) — bypass long-only strict routing in WEAK_BEAR.
    private final java.util.Set<String> inverseEtfAssets;
    // Safe-haven assets that outperform during bear markets — get relaxed MACD gate in WEAK_BEAR.
    private final java.util.Set<String> safeHavenAssets;
    
    private final BrokerClient client;
    private final Config config;
    private final MACDStrategy macdStrategy;
    private final MeanReversionStrategy meanReversionStrategy;
    private final MomentumStrategy momentumStrategy;
    private final MultiTimeframeAnalyzer multiTimeframeAnalyzer;
    private final ScalpStrategy scalpStrategy;
    private final OpeningRangeBreakoutStrategy orbStrategy;
    private MarketRegime currentRegime = MarketRegime.RANGE_BOUND;
    private String activeStrategy = "None";
    // 2026-10-29 modernization (item 3): a real confidence number where one naturally exists
    // (currently only MTF Direct Buy's own mtfAnalysis.confidence()), neutral (0.5) everywhere
    // else. Lets a limited position slot go to the highest-confidence candidate firing in the
    // same cycle instead of whichever symbol a HashSet happens to iterate first -- without
    // inventing a confidence number for strategies (ORB, Momentum, MACD paths) that don't have
    // one, which would just be adding an untested parameter dressed up as a signal.
    private double lastSignalConfidence = 0.5;
    private double latestVix = 20.0;
    private final java.util.EnumSet<StrategyGate> gates = java.util.EnumSet.noneOf(StrategyGate.class);
    public java.util.Set<StrategyGate> entryGates() { return java.util.Set.copyOf(gates); }
    public java.util.Set<StrategyGate> shadowGates() {
        return lastAudit == null || auditOnly == null || lastAudit.route() == MtfEntryAudit.Route.UNAVAILABLE
                ? java.util.Set.of() : auditOnly.entryGates();
    }

    private TradingSignal trace(StrategyGate.Family family, TradingSignal signal) {
        gates.add(StrategyGate.classify(family, signal));
        return signal;
    }

    private StrategyManager auditOnly;
    private MtfEntryAudit.Observation lastAudit;
    public MtfEntryAudit.Observation lastMtfAudit() { return lastAudit; }

    // A rolling window stays at 100 elements. Count distinct completed sessions,
    // not polls or elapsed weekends. A continuous spell cannot re-arm itself.
    static final class Deferral {
        private long last;
        private int elapsed;
        private boolean started;

        synchronized int advance(long session) {
            if (!started || session < last) {
                elapsed = 0;
                started = true;
            } else if (session > last && elapsed < MAX_WEAK_BULL_DEFER_DAYS) {
                elapsed++;
            }
            last = session;
            return elapsed;
        }
    }
    private final java.util.Map<String, Deferral> weakBullDeferral = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_WEAK_BULL_DEFER_DAYS = 2;

    public StrategyManager(BrokerClient client) {
        this(client, null, null);
    }
    
    public StrategyManager(BrokerClient client, MultiTimeframeAnalyzer multiTimeframeAnalyzer) {
        this(client, multiTimeframeAnalyzer, null);
    }
    
    public StrategyManager(BrokerClient client, MultiTimeframeAnalyzer multiTimeframeAnalyzer, Config config) {
        this.client = client;
        this.config = config;
        this.macdStrategy = new MACDStrategy();
        this.meanReversionStrategy = new MeanReversionStrategy();
        this.momentumStrategy = config != null ? new MomentumStrategy(config) : new MomentumStrategy();
        this.multiTimeframeAnalyzer = multiTimeframeAnalyzer;
        this.scalpStrategy = (config != null && client != null) ? new ScalpStrategy(client, config) : null;
        this.orbStrategy = new OpeningRangeBreakoutStrategy();
        this.momentumAssets = config != null ? config.getMomentumAssets()
            : java.util.Set.of("GLD","SLV","TLT","XLU","NVDA","TSLA","META","XLE","XLK","XOP","URA","GRID");
        this.inverseEtfAssets = config != null ? config.getInverseEtfSymbols()
            : java.util.Set.of("SH","PSQ","RWM","DOG","SQQQ");
        this.safeHavenAssets = java.util.Set.of("GLD","TLT","XLU","SLV");

        if (multiTimeframeAnalyzer != null) {
            logger.info("StrategyManager initialized with multi-timeframe analysis + Momentum Strategy");
        }
    }

    /** Called by ProfileManager before each evaluate() to pass current VIX for threshold scaling. */
    public void setLatestVix(double vix) {
        this.latestVix = vix;
    }

    /**
     * Injects a replay clock into the sub-strategies that read wall-clock time directly
     * (ORB's trading-window checks, Scalp's window/cooldown checks) — used only by the
     * backtest harness. Live trading never calls this, so both keep their real-clock default.
     */
    public void setNowSupplier(java.util.function.Supplier<java.time.ZonedDateTime> supplier) {
        orbStrategy.setNowSupplier(supplier);
        if (scalpStrategy != null) {
            scalpStrategy.setNowSupplier(supplier);
        }
    }

    /**
     * Evaluate trading signal using regime-based strategy selection.
     */
    public TradingSignal evaluate(String symbol, double currentPrice, double positionQty,
                                 MarketRegime regime) {
        gates.clear();
        lastAudit = null;
        rankedScore = 0;
        flatContext = positionQty == 0 ? new EntryContext(symbol,currentPrice,regime,DecisionCycle.frontier()) : null;
        if (auditOnly != null && (positionQty != 0 || regime != MarketRegime.WEAK_BULL))
            auditOnly.weakBullDeferral.remove(symbol);
        currentRegime = regime == null ? MarketRegime.HIGH_VOLATILITY : regime;
        var candidate = evaluateCandidate(symbol, currentPrice, positionQty, currentRegime);
        return enforceEntryRules(candidate, symbol, regime);
    }

    private record EntryContext(String symbol, double price, MarketRegime regime, java.time.Instant cut) {}
    private EntryContext flatContext;
    private double rankedScore;
    public double rankedScore() { return rankedScore; }

    public void repeatedSlot() {
        gates.remove(StrategyGate.E2_NO_DATA);
        gates.add(StrategyGate.E2_REPEATED);
    }

    /** One decision for the same flat symbol, price and completed-bar frontier.
     * A ranking score never increases position size or confidence. */
    public TradingSignal routeRanked(String symbol, double price, MarketRegime regime,
                                     TradingSignal incumbent, RankedUniverse.Pick pick) {
        var cut = DecisionCycle.frontier();
        var context = flatContext;
        flatContext = null;
        rankedScore = getLastSignalConfidence();
        boolean needsConfirmation = incumbent instanceof TradingSignal.Buy && !inverseEtfAssets.contains(symbol);
        if (cut == null || !new EntryContext(symbol,price,regime,cut).equals(context)) {
            gates.add(StrategyGate.E2_NO_DATA);
            return needsConfirmation ? new TradingSignal.Hold("E2: invalid evaluation context") : incumbent;
        }
        if (pick == null || !pick.current(symbol,regime,cut)) {
            gates.add(Math.floorMod(cut.getEpochSecond(),300) >= 120 ? StrategyGate.E2_WAIT_SLOT
                    : pick == null ? StrategyGate.E2_NO_DATA : StrategyGate.E2_REPEATED);
            return needsConfirmation ? new TradingSignal.Hold("E2: waiting for fresh closed bars") : incumbent;
        }
        gates.add(switch(pick.market()) {
            case "UP" -> StrategyGate.E2_MARKET_UP;
            case "DOWN" -> StrategyGate.E2_MARKET_DOWN;
            case "RANGE" -> StrategyGate.E2_MARKET_RANGE;
            case "HIGH_VOLATILITY" -> StrategyGate.E2_MARKET_HIGH_VOLATILITY;
            default -> StrategyGate.E2_MARKET_UNKNOWN;
        });
        for (var p : pick.proposals()) if (p.eligible()) {
            switch (p.source()) {
                case "ORB" -> gates.add(StrategyGate.E2_ORB);
                case "TREND" -> gates.add(StrategyGate.E2_TREND);
                case "MOMENTUM" -> gates.add(StrategyGate.E2_MOMENTUM);
                case "MEAN_REVERSION" -> gates.add(StrategyGate.E2_MEAN_REVERSION);
            }
        }
        // Never replace a SELL, a quality/risk veto, a hedge or a dedicated scalp.
        if (!needsConfirmation) {
            gates.add(pick.best().isPresent() ? StrategyGate.E2_VETO : StrategyGate.E2_NO_SETUP);
            return incumbent;
        }
        boolean opening = "ORB".equals(activeStrategy);
        var best = opening ? pick.proposals().stream()
                .filter(p -> "ORB".equals(p.source()) && p.eligible() && p.score()>0 && p.score()<=1)
                .findFirst() : pick.best();
        if (best.isEmpty() || !("UP".equals(pick.market()) || "RANGE".equals(pick.market()))) {
            gates.add(StrategyGate.E2_NO_SETUP);
            return new TradingSignal.Hold("E2: no intraday confirmation");
        }
        if (!pick.qualityConfirmed()) {
            if (regime == MarketRegime.WEAK_BEAR) {
                gates.add(StrategyGate.E2_WEAK_BEAR_QUALITY);
                return new TradingSignal.Hold("E2: insufficient weak-bear confirmation");
            }
            gates.add(StrategyGate.E2_RANGE_DEFERRED);
        }
        if (!(Double.isFinite(price) && price > 0 && Double.isFinite(pick.reference())
                && pick.reference() > 0 && Math.abs(price / pick.reference() - 1) <= .002)) {
            gates.add(StrategyGate.E2_PRICE);
            return new TradingSignal.Hold("E2: price moved");
        }
        var signal = enforceEntryRules(incumbent,symbol,regime);
        if (signal instanceof TradingSignal.Buy) {
            rankedScore = pick.priority(best.get().score());
            activeStrategy = "E2_" + best.get().source() + " / " + activeStrategy;
            gates.add(StrategyGate.E2_SELECTED);
        }
        return signal;
    }

    private boolean weakBearRestricted(String symbol) {
        return config != null && config.isRegimeStrictRoutingEnabled()
                && !inverseEtfAssets.contains(symbol) && !momentumAssets.contains(symbol);
    }

    // Early ORB, direct MTF and scalp decisions do not necessarily traverse
    // evaluateWithHistory. Apply the same exposure restrictions at the boundary.
    TradingSignal enforceEntryRules(TradingSignal candidate, String symbol, MarketRegime regime) {
        var signal = EntryRegimePolicy.filter(candidate, regime);
        if (!(signal instanceof TradingSignal.Buy || signal instanceof TradingSignal.ScalpBuy)) return signal;
        if (regime == MarketRegime.WEAK_BEAR && weakBearRestricted(symbol)) {
            gates.add(StrategyGate.WEAK_BEAR_STRICT);
            return new TradingSignal.Hold("WEAK_BEAR strict — no new longs on non-momentum asset");
        }
        if (regime == MarketRegime.STRONG_BEAR && !inverseEtfAssets.contains(symbol)) {
            gates.add(StrategyGate.STRONG_BEAR_BLOCK);
            return new TradingSignal.Hold("STRONG_BEAR — no new long entries");
        }
        if (inverseEtfAssets.contains(symbol) && regime != MarketRegime.WEAK_BEAR && regime != MarketRegime.STRONG_BEAR) {
            gates.add(StrategyGate.INVERSE_OUTSIDE_BEAR);
            return new TradingSignal.Hold("Inverse asset outside bearish regime");
        }
        if (signal instanceof TradingSignal.ScalpBuy && (regime == MarketRegime.STRONG_BEAR
                || (regime == MarketRegime.RANGE_BOUND && config != null && config.isScalpRangeBoundDisabled()))) {
            gates.add(StrategyGate.SCALP_BLOCK);
            return new TradingSignal.Hold("Scalp disabled for regime");
        }
        return signal;
    }

    private TradingSignal evaluateCandidate(String symbol, double currentPrice, double positionQty,
                                            MarketRegime regime) {
        activeStrategy = "None";
        if (positionQty > 0 || regime != MarketRegime.WEAK_BULL) weakBullDeferral.remove(symbol);
        lastSignalConfidence = 0.5; // reset every call -- see the field's own comment
        try {
            // ── Opening Range Breakout (morning power hour: 10:00–11:30am ET) ──
            // ORB identifies structural price levels (first 30-min supply/demand balance)
            // rather than lagging MACD derivatives. During the active window it takes
            // priority over MTF/MACD for BUY signals; SELL signals (structure failure)
            // are returned any time during the day. Outside the window it returns HOLD
            // and falls through to the MTF/MACD path below.
            if (client != null) {
                var orbSignal = orbStrategy.evaluate(symbol, currentPrice, positionQty, client);
                if (orbSignal instanceof TradingSignal.Buy || orbSignal instanceof TradingSignal.Sell) {
                    // Do not route a breakout around existing directional BUY vetoes.
                    // A SELL must remain independent of daily data and volume checks.
                    if (orbSignal instanceof TradingSignal.Buy) {
                        var veto = breakoutVeto(symbol, currentPrice);
                        if (veto != null) {
                            gates.add(switch (veto.reason()) {
                                case "ORB: downtrend" -> StrategyGate.ORB_TREND;
                                case "ORB: low volume" -> StrategyGate.ORB_VOLUME;
                                case "ORB: intraday decline" -> StrategyGate.ORB_INTRADAY;
                                default -> StrategyGate.ORB_OTHER;
                            });
                            return veto;
                        }
                        if (!orbStrategy.isActiveWindow() || !orbStrategy.hasLevel(symbol))
                            return new TradingSignal.Hold("ORB: entry window expired");
                    }
                    activeStrategy = "ORB";
                    logger.info("strategy_candidate regime={} strategy=ORB action={}",
                        regime, orbSignal instanceof TradingSignal.Buy ? "BUY" : "SELL");
                    return orbSignal;
                }
            }

            var bars = DecisionCycle.history(client.getMarketHistory(symbol, 100), "1Day");
            var closes = bars.stream().map(Bar::close).toList();
            var volumes = bars.stream().mapToLong(Bar::volume).boxed().toList();

            if (positionQty == 0 && (!Double.isFinite(currentPrice) || currentPrice <= 0
                    || closes.stream().anyMatch(c -> !Double.isFinite(c) || c <= 0))) {
                gates.add(StrategyGate.DAILY_INVALID);
                return new TradingSignal.Hold("Invalid daily prices");
            }
            if (closes.size() < 50) {
                logger.warn("Insufficient history: {} bars (need 50+)", closes.size());
                return new TradingSignal.Hold("Insufficient history");
            }

            // Mean reversion legitimately buys below SMA — skip trend/volume guards for it.
            // Momentum assets in RANGE_BOUND use MACD (not mean reversion), so they still
            // need the downtrend guard. Only true mean-reversion entries (non-momentum assets
            // in RANGE_BOUND) skip the guard. Bug: the old blanket flag allowed MACD entries
            // on AMD/MSFT/QQQ to bypass the downtrend check, causing losses on Jul 7 2026.
            boolean isMeanReversion = (regime == MarketRegime.RANGE_BOUND) && !momentumAssets.contains(symbol);
            // Set to true when MTF strongly confirms BUY for momentum assets — passed to
            // evaluateWithHistory so it can relax the MACD entry threshold in WEAK_BEAR.
            boolean highMtfBuy = false;

            // Check multi-timeframe alignment if enabled
            MultiTimeframeAnalysis latestMtfAnalysis = null;
            if (multiTimeframeAnalyzer != null) {
                MultiTimeframeAnalysis mtfAnalysis = multiTimeframeAnalyzer.analyze(symbol);
                latestMtfAnalysis = mtfAnalysis;
                if (positionQty == 0 && DecisionCycle.frontier() != null && config != null
                        && !inverseEtfAssets.contains(symbol) && regime != MarketRegime.HIGH_VOLATILITY
                        && regime != MarketRegime.STRONG_BEAR) {
                    recordAlternative(symbol, currentPrice, regime, bars, closes, volumes,
                            isMeanReversion, mtfAnalysis);
                }
                if (positionQty == 0 && DecisionCycle.frontier() != null && mtfAnalysis.signals().isEmpty())
                    return new TradingSignal.Hold("MTF data unavailable");

                logger.debug("Multi-timeframe: {}", mtfAnalysis.getSummary());

                // Hold only when BOTH not-aligned AND low confidence — high-confidence
                // signals with imperfect timeframe alignment are still tradeable.
                if (!mtfAnalysis.aligned() && mtfAnalysis.confidence() < 0.6) {
                    logger.info("{}: Timeframes not aligned ({}), holding",
                        symbol, mtfAnalysis.getAlignedCount() + "/" + mtfAnalysis.signals().size());
                    return new TradingSignal.Hold("Timeframes not aligned");
                }

                // Use multi-timeframe recommendation if confidence is high
                double mtfDirectBuyThreshold = config != null ? config.getMtfDirectBuyConfidenceThreshold() : 0.70;
                if (mtfAnalysis.confidence() > mtfDirectBuyThreshold) {
                    activeStrategy = "Multi-timeframe";
                    // SELL and HOLD are always authoritative — exit or wait immediately.
                    if (mtfAnalysis.recommendation() != MultiTimeframeAnalyzer.SignalType.BUY) {
                        return switch (mtfAnalysis.recommendation()) {
                            case SELL -> new TradingSignal.Sell("Multi-timeframe SELL signal");
                            default   -> new TradingSignal.Hold("Multi-timeframe HOLD");
                        };
                    }

                    // MTF says BUY. For non-range-bound regimes, momentum assets need their
                    // own strict entry conditions (MACD). MTF BUY is necessary but not sufficient
                    // — fall through to evaluateWithHistory() with the high-confidence flag.
                    // Momentum assets AND inverse ETFs defer to evaluateWithHistory for full validation.
                    // Inverse ETFs need the MACD-0.20 bypass in evaluateWithHistory — letting them
                    // return Buy directly here would skip that gate entirely.
                    boolean mtfDirectBuyDisabled = config != null && config.isMtfDirectBuyDisabled();
                    if (!isMeanReversion && (momentumAssets.contains(symbol) || inverseEtfAssets.contains(symbol))) {
                        if (momentumAssets.contains(symbol)) {
                            highMtfBuy = true;
                            logger.info("{}: MTF BUY ({}%) deferred to regime strategy for entry validation",
                                symbol, (int)(mtfAnalysis.confidence() * 100));
                        } else {
                            logger.info("{}: MTF BUY ({}%) deferred to inverse ETF evaluation",
                                symbol, (int)(mtfAnalysis.confidence() * 100));
                        }
                        // fall through to evaluateWithHistory() below
                    } else if (mtfDirectBuyDisabled) {
                        // 2026-11-05: disabled on fresh evidence -- consistently the largest and
                        // most negative bucket (180d net -14 to -17, ~285-298 trades) across two
                        // independent gated-harness checks a week apart, while SCALP/ORB were
                        // consistently positive over the same windows. Defer to the regime
                        // strategy (evaluateWithHistory) instead of buying directly.
                        logger.info("{}: MTF Direct Buy disabled — deferring to regime strategy", symbol);
                        // fall through to evaluateWithHistory() below
                    } else {
                        // Non-momentum assets and range-bound: use MTF BUY directly after quality gates.
                        // When all gates block the trade, still try scalp — it uses intraday 15-min
                        // data and is not regime-dependent; a blocked MTF BUY doesn't mean
                        // scalp conditions are also unmet.
                        TradingSignal mtfBlockSignal = null;
                        if (!isMeanReversion) {
                            // In WEAK_BEAR, only safe havens (GLD, TLT, XLU, SLV) may trade via
                            // the direct MTF path — other assets buy against the regime trend.
                            if (regime == MarketRegime.WEAK_BEAR && !safeHavenAssets.contains(symbol)) {
                                logger.info("{}: Blocked MTF BUY — WEAK_BEAR, not a safe-haven asset", symbol);
                                mtfBlockSignal = new TradingSignal.Hold("WEAK_BEAR — MTF BUY blocked for non-safe-haven");
                            } else if (isShortTermDowntrend(closes, currentPrice, bars.getLast().timestamp())) {
                                logger.info("{}: Blocked MTF BUY — downtrend (price below declining SMA)", symbol);
                                mtfBlockSignal = new TradingSignal.Hold("Downtrend — blocking BUY");
                            } else if (!isVolumeConfirming(volumes)) {
                                logger.info("{}: Blocked MTF BUY — low volume (below 70% of 20-bar avg)", symbol);
                                mtfBlockSignal = new TradingSignal.Hold("Low volume — BUY not confirmed");
                            } else if (!closes.isEmpty()) {
                                // Block if stock already down >0.5% intraday — MTF uses 15-min data
                                // and can fire BUY while the stock is actively gapping down on the day.
                                double prevClose = closes.get(closes.size() - 1);
                                if (prevClose > 0) {
                                    double intradayPct = (currentPrice - prevClose) / prevClose * 100.0;
                                    if (intradayPct < -0.50) {
                                        logger.info("{}: Blocked MTF BUY — intraday down {}%",
                                            symbol, String.format("%.2f", intradayPct));
                                        mtfBlockSignal = new TradingSignal.Hold(
                                            String.format("Intraday down %.2f%% — blocking MTF BUY", intradayPct));
                                    }
                                }
                            }
                        }
                        if (mtfBlockSignal != null) {
                            // MTF BUY blocked — give scalp a chance before returning HOLD.
                            // Scalp evaluates intraday conditions independently of regime/MTF.
                            if (scalpStrategy != null && positionQty == 0
                                    && regime != MarketRegime.STRONG_BEAR
                                    && regime != MarketRegime.HIGH_VOLATILITY
                                    && !(config != null && config.isScalpRangeBoundDisabled()
                                         && regime == MarketRegime.RANGE_BOUND)) {
                                var scalpSignal = scalpStrategy.evaluate(symbol, currentPrice, positionQty);
                                if (scalpSignal instanceof TradingSignal.ScalpBuy) {
                                    activeStrategy = "Scalp (15-min)";
                                    return scalpSignal;
                                }
                            }
                            return mtfBlockSignal;
                        }
                        activeStrategy = "MTF Direct Buy";
                        lastSignalConfidence = mtfAnalysis.confidence();
                        return new TradingSignal.Buy("Multi-timeframe BUY signal");
                    }
                }
            }

            return evaluateDaily(symbol, currentPrice, positionQty, regime, bars, closes, volumes,
                    isMeanReversion, highMtfBuy, latestMtfAnalysis);

        } catch (Exception e) {
            logger.error("Error evaluating strategy", e);
            return new TradingSignal.Hold("Error: " + e.getMessage());
        }
    }

    // Isolate mutable strategy state (including MACD deferral) and use the
    // same daily guards with no broker, no scalp, no direct MTF entry and
    // no second ORB evaluation. Never return an order-capable signal.
    private void recordAlternative(String symbol, double price, MarketRegime regime, List<Bar> bars,
            List<Double> closes, List<Long> volumes, boolean meanReversion, MultiTimeframeAnalysis analysis) {
        String context = org.slf4j.MDC.get("decision");
        try {
            org.slf4j.MDC.put("decision", "MTF_SHADOW_ONLY");
            var route = MtfEntryAudit.route(analysis);
            if (route == MtfEntryAudit.Route.UNAVAILABLE) {
                lastAudit = new MtfEntryAudit.Observation(route, MtfEntryAudit.Outcome.UNAVAILABLE);
                return;
            }
            if (auditOnly == null) auditOnly = new StrategyManager(null, null, config);
            auditOnly.gates.clear();
            auditOnly.latestVix = latestVix;
            auditOnly.currentRegime = regime;
            auditOnly.activeStrategy = "None";
            // No MTF relaxation. Every eligible route must earn a standalone strategy BUY.
            var proposal = auditOnly.evaluateDaily(symbol, price, 0, regime, bars, closes, volumes,
                    meanReversion, false, null);
            var outcome = MtfEntryAudit.Outcome.HOLD;
            if (proposal instanceof TradingSignal.Buy) {
                outcome = MtfEntryAudit.admits(route)
                        ? MtfEntryAudit.Outcome.BUY : MtfEntryAudit.Outcome.FILTERED_BUY;
            }
            lastAudit = new MtfEntryAudit.Observation(route, outcome);
        } catch (RuntimeException failedAudit) {
            lastAudit = new MtfEntryAudit.Observation(MtfEntryAudit.Route.UNAVAILABLE, MtfEntryAudit.Outcome.ERROR);
        } finally {
            if (context == null) org.slf4j.MDC.remove("decision");
            else org.slf4j.MDC.put("decision", context);
        }
    }

    private TradingSignal evaluateDaily(String symbol, double currentPrice, double positionQty,
            MarketRegime regime, List<Bar> bars, List<Double> closes, List<Long> volumes,
            boolean isMeanReversion, boolean highMtfBuy, MultiTimeframeAnalysis latestMtfAnalysis) {
        var lastDaily = bars.getLast().timestamp();
        long session = lastDaily == null ? closes.size()
                : lastDaily.atZone(java.time.ZoneId.of("America/New_York")).toLocalDate().toEpochDay();
        var signal = evaluateWithHistory(symbol, currentPrice, positionQty, closes, regime, highMtfBuy, session);

        // A MACD fallback on a range asset must still pass directional guards.
        // Preserve the existing stricter guards on momentum names.
        boolean rangeDip = isMeanReversion && activeStrategy.equals("Mean Reversion");
        if (signal instanceof TradingSignal.Buy && !rangeDip) {
            // 1. Block if price is in a short-term or medium-term downtrend
            if (isShortTermDowntrend(closes, currentPrice, bars.getLast().timestamp())) {
                gates.add(fallingBelow20(closes, currentPrice)
                        ? StrategyGate.TREND_SMA20_DOWN : StrategyGate.TREND_BELOW_SMA50);
                logger.info("{}: Blocked {} BUY — downtrend detected", symbol, activeStrategy);
                return new TradingSignal.Hold("Downtrend — blocking BUY");
            }
            // 2. Block if volume is too low to support the move
            if (!isVolumeConfirming(volumes)) {
                gates.add(validVolumeWindow(volumes) ? StrategyGate.VOLUME_LOW : StrategyGate.VOLUME_INVALID);
                logger.info("{}: Blocked {} BUY — low volume", symbol, activeStrategy);
                return new TradingSignal.Hold("Low volume — BUY not confirmed");
            }
            // 3. Block if the symbol is already down > 0.5% from yesterday's close.
            // MACD uses daily bars — a BUY signal from yesterday's data does not mean today
            // is a good day to enter. If the stock is actively declining intraday, entering
            // long adds to an active downtrend.
            // Threshold history: 1.0% → 0.7% (Aug 10 NVDA, fell -0.84%) → 0.5% (Aug 17 AMD,
            // fell -0.68% and slipped through the 0.7% gate, hit stop immediately).
            // Matches the MTF-path gate at line 164. Normal morning chop ≤0.3–0.4% is unaffected.
            if (!closes.isEmpty()) {
                double yesterdayClose = closes.get(closes.size() - 1);
                if (yesterdayClose > 0) {
                    double intradayPct = (currentPrice - yesterdayClose) / yesterdayClose * 100.0;
                    if (intradayPct < -0.50) {
                        gates.add(StrategyGate.INTRADAY_DOWN);
                        logger.info("{}: Blocked {} BUY — down {}% on the day vs yesterday close",
                            symbol, activeStrategy, String.format("%.2f", intradayPct));
                        return new TradingSignal.Hold(
                            String.format("Intraday down %.2f%% — blocking BUY (entry against day trend)", intradayPct));
                    }
                }
            }
            // 4. MTF confidence gradient veto (0.6–0.7): strategy says BUY but MTF is leaning
            //    SELL/HOLD at medium confidence — don't fight a conflicting signal.
            //    Below 0.6 we already returned HOLD above; above 0.7 MTF was authoritative.
            //    This window specifically catches the ambiguous middle zone.
            if (latestMtfAnalysis != null) {
                double conf = latestMtfAnalysis.confidence();
                if (conf >= 0.6 && conf <= 0.7
                        && latestMtfAnalysis.recommendation() != MultiTimeframeAnalyzer.SignalType.BUY) {
                    gates.add(StrategyGate.MTF_GRADIENT);
                    logger.info("{}: MTF gradient veto — strategy BUY blocked by MTF {} at {}% confidence",
                        symbol, latestMtfAnalysis.recommendation(), (int)(conf * 100));
                    return new TradingSignal.Hold(
                        String.format("MTF gradient veto (%s at %.0f%% confidence)",
                            latestMtfAnalysis.recommendation(), conf * 100));
                }
            }
        }

        if (signal instanceof TradingSignal.Buy) gates.add(StrategyGate.DAILY_CONFIRMED);

        // Scalp overlay — check intraday conditions AFTER regime signal.
        // Fires only when: positionQty==0, scalp window active, and not in a crash regime.
        // ScalpBuy overrides a HOLD from the regime strategy, allowing fast intraday entries
        // the daily-bar strategies miss. Does NOT override an existing SELL signal.
        if (scalpStrategy != null
                && positionQty == 0
                && signal instanceof TradingSignal.Hold
                && regime != MarketRegime.STRONG_BEAR
                && regime != MarketRegime.HIGH_VOLATILITY
                && !(config != null && config.isScalpRangeBoundDisabled()
                     && regime == MarketRegime.RANGE_BOUND)) {
            var scalpSignal = scalpStrategy.evaluate(symbol, currentPrice, positionQty);
            if (scalpSignal instanceof TradingSignal.ScalpBuy) {
                activeStrategy = "Scalp (15-min)";
                return scalpSignal;
            }
        }

        return signal;
    }

    /**
     * Evaluate with regime and price history.
     */
    public TradingSignal evaluateWithHistory(String symbol, double currentPrice, double positionQty,
                                            List<Double> history, MarketRegime regime) {
        return evaluateWithHistory(symbol, currentPrice, positionQty, history, regime, false);
    }

    /**
     * Evaluate with regime, price history, and MTF confidence flag.
     * highMtfConfidence=true relaxes the MACD entry threshold in WEAK_BEAR for momentum assets.
     */
    public TradingSignal evaluateWithHistory(String symbol, double currentPrice, double positionQty,
                                            List<Double> history, MarketRegime regime,
                                            boolean highMtfConfidence) {
        gates.clear();
        lastAudit = null;
        if (positionQty != 0 || regime != MarketRegime.WEAK_BULL) weakBullDeferral.remove(symbol);
        // Compatibility for callers with undated, growing histories.
        return evaluateWithHistory(symbol, currentPrice, positionQty, history, regime, highMtfConfidence, history.size());
    }

    private TradingSignal evaluateWithHistory(String symbol, double currentPrice, double positionQty,
                                              List<Double> history, MarketRegime regime,
                                              boolean highMtfConfidence, long session) {
        if (regime == null) regime = MarketRegime.HIGH_VOLATILITY;
        currentRegime = regime;

        // Check if this is a momentum asset (should use momentum strategy in uptrends)
        boolean isMomentumAsset = momentumAssets.contains(symbol);
        
        // Select strategy based on regime AND asset type
        TradingSignal signal = switch (regime) {
            case STRONG_BULL -> {
                if (isMomentumAsset) {
                    // Momentum assets in strong bull: Use Momentum Strategy (buy strength)
                    activeStrategy = "Momentum (Strong Bull)";
                    var momSig = trace(StrategyGate.Family.MOMENTUM, momentumStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history));
                    if (!(momSig instanceof TradingSignal.Hold)) yield momSig;
                    // Momentum said HOLD — RSI is likely above 65 in an extended bull run.
                    // In STRONG_BULL, RSI 65-72 is normal continuation; fall back to MACD.
                    activeStrategy = "MACD Trend (Strong Bull, Mom Fallback)";
                    var macdFallback = rsiFilteredBuy(
                        trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, 0.0)),
                        history, symbol, positionQty, 72.0);
                    if (!(macdFallback instanceof TradingSignal.Hold)) yield macdFallback;
                    // Last resort: high-confidence MTF with price above SMA-20 and RSI in range.
                    // RSI cap raised 75→80: in STRONG_BULL+VIX≤12, momentum stocks (GLD, OIH)
                    // legitimately sustain RSI 75-80 for weeks — that's trend continuation, not
                    // exhaustion. Still guarded by 80%+ MTF confidence + price > SMA-20.
                    if (highMtfConfidence && positionQty == 0 && history.size() >= 20) {
                        double sma20mtf = history.stream().skip(history.size() - 20).mapToDouble(d -> d).average().orElse(0);
                        double rsiMtf = RSIStrategy.calculateRSI(history, 14);
                        if (currentPrice > sma20mtf && rsiMtf >= 38.0 && rsiMtf <= 80.0) {
                            activeStrategy = "MTF Trend Entry (Strong Bull)";
                            logger.info("{}: STRONG_BULL high-MTF trend entry — price ${} above SMA-20 ${}, RSI {}",
                                symbol, String.format("%.2f", currentPrice),
                                String.format("%.2f", sma20mtf), String.format("%.1f", rsiMtf));
                            yield new TradingSignal.Buy(String.format(
                                "STRONG_BULL MTF entry: price above SMA-20 (%.2f > %.2f), RSI=%.1f",
                                currentPrice, sma20mtf, rsiMtf));
                        } else {
                            logger.info("{}: MTF Trend Entry skipped — price ${} vs SMA-20 ${}, RSI {} [aboveSma={} rsiOk={}]",
                                symbol,
                                String.format("%.2f", currentPrice), String.format("%.2f", sma20mtf),
                                String.format("%.1f", rsiMtf),
                                currentPrice > sma20mtf,
                                rsiMtf >= 38.0 && rsiMtf <= 80.0);
                        }
                    }
                    yield momSig; // HOLD
                } else {
                    // Regular assets: MACD Trend Following, gated by RSI to prevent extended entries
                    activeStrategy = "MACD Trend";
                    var macdSig = rsiFilteredBuy(
                        trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history)),
                        history, symbol, positionQty);
                    if (!(macdSig instanceof TradingSignal.Hold)) yield macdSig;

                    // RSI dip-buy fallback: MACD histogram hasn't crossed yet but price has
                    // pulled back to a healthy RSI level inside a confirmed uptrend.
                    // Entry condition: price above SMA-20 (trend intact) + RSI 42–55 (dip zone).
                    // Captures the "first pullback in a new uptrend" before the daily MACD
                    // generates its delayed crossover signal.
                    if (positionQty == 0 && history.size() >= 20) {
                        double sma20 = history.stream()
                            .skip(history.size() - 20).mapToDouble(d -> d).average().orElse(0);
                        double rsiNow = RSIStrategy.calculateRSI(history, 14);
                        if (currentPrice > sma20 && rsiNow >= 42.0 && rsiNow <= 55.0) {
                            activeStrategy = "RSI Dip Buy (Strong Bull)";
                            logger.info("{}: STRONG_BULL dip-buy — price ${} above SMA-20 ${}, RSI {}",
                                symbol, String.format("%.2f", currentPrice),
                                String.format("%.2f", sma20), String.format("%.1f", rsiNow));
                            yield new TradingSignal.Buy(String.format(
                                "STRONG_BULL dip: SMA-20 intact, RSI=%.1f (pullback entry)", rsiNow));
                        }
                    }
                    yield macdSig; // HOLD
                }
            }
            case STRONG_BEAR -> {
                if (positionQty == 0) {
                    // Bear market: never open new long positions — wait for regime to change.
                    activeStrategy = "Bear Market Block";
                    yield new TradingSignal.Hold("STRONG_BEAR — no new long entries");
                }
                // Already holding: use MACD to find the best exit
                activeStrategy = "MACD Exit (Strong Bear)";
                yield trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history));
            }
            case WEAK_BULL -> {
                // In a weak bull market, Momentum strategy fires first for ALL symbols.
                // Previously only "momentum assets" got Momentum routing — non-momentum ETFs
                // (IWM, QQQ, XLF, XLV, AAPL etc.) went straight to MACD, which produced
                // 100% MACD trades even in WEAK_BULL (confirmed Jul 28-31 2026: 10/10 MACD).
                // Momentum's RSI, SMA, and 3-bar consistency checks naturally filter bad setups;
                // MACD is the fallback when Momentum says HOLD.
                activeStrategy = "Momentum (Weak Bull)";
                var momSignal = trace(StrategyGate.Family.MOMENTUM, momentumStrategy.evaluateWeakBull(symbol, currentPrice, positionQty, history));
                if (!(momSignal instanceof TradingSignal.Hold)) {
                    weakBullDeferral.remove(symbol);
                    yield momSignal;
                }
                // Momentum said HOLD on this cycle — before falling back to MACD, check whether
                // Momentum is genuinely close to firing on its own (at most one of its structural
                // gates failing). MACD's single-condition threshold almost always clears before
                // Momentum's five-condition conjunction does, so without this deference check
                // MACD claims the symbol first every time and Momentum never gets a turn — this
                // was confirmed directly via a 45-day/17-symbol walk-forward replay (0 Momentum
                // trades, 100% MACD). Only applies to new entries (positionQty==0); MACD's
                // bearish-crossover SELL path for an existing position is untouched.
                // Bounded to MAX_WEAK_BULL_DEFER_DAYS trading days: a symbol that stays "close"
                // without ever fully resolving would otherwise block MACD indefinitely with no
                // compensating benefit — the grace period caps that downside.
                if (positionQty == 0 && momentumStrategy.isCloseToWeakBullEntry(currentPrice, history)) {
                    int daysDeferred = weakBullDeferral.computeIfAbsent(symbol, k -> new Deferral()).advance(session);
                    if (daysDeferred < MAX_WEAK_BULL_DEFER_DAYS) {
                        activeStrategy = "Momentum (Weak Bull, deferring MACD)";
                        yield new TradingSignal.Hold(String.format(
                            "Momentum close to firing — deferring MACD fallback (day %d/%d)",
                            daysDeferred + 1, MAX_WEAK_BULL_DEFER_DAYS));
                    }
                    // Stay eligible until the near-entry spell ends.
                } else {
                    weakBullDeferral.remove(symbol);
                }
                // Momentum said HOLD and isn't close (or its grace period expired) — fall back
                // to MACD in "sustained uptrend" mode.
                // histogramThreshold=0.0 activates the sustainedUptrend check in MACDStrategy,
                // which accepts an established positive MACD without requiring a growing histogram.
                // In VIX=12 slow grinds, MACD crossed bullish days ago and the histogram plateaued;
                // the default "growing" requirement permanently blocks entry in these markets.
                // RSI cap raised 65→70: RSI 65-70 is normal momentum in a bull, not overextension.
                // WEAK_BULL_MACD_FALLBACK_DISABLED (2026-09-24, user-approved): this entry path was
                // net-negative in every replay (19d/45d old sampling, 19d intrabar: -14.6/-31.7/-23.5)
                // and never won live attribution. Entries are skipped, but MACD stays consulted for
                // an already-held position so its bearish-crossover SELL still works.
                boolean macdEntryDisabled = config != null && config.isWeakBullMacdFallbackDisabled() && positionQty == 0;
                if (!macdEntryDisabled) {
                    activeStrategy = isMomentumAsset ? "MACD Trend (Weak Bull, Mom Fallback)" : "MACD Trend (Weak Bull)";
                    var macdSignal = rsiFilteredBuy(
                        trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, 0.0)),
                        history, symbol, positionQty, 70.0);
                    if (!(macdSignal instanceof TradingSignal.Hold)) yield macdSignal;
                }

                // Last resort for high-confidence MTF signals: if both Momentum and MACD say
                // HOLD but MTF is ≥80% confident AND price is above SMA-20 AND RSI is normal,
                // enter on trend confirmation. In VIX=12 slow grinds the daily MACD histogram
                // is near-zero (neither growing nor clearly positive), blocking entry despite a
                // clear uptrend confirmed by multiple timeframes. Price > SMA-20 with normal RSI
                // is a minimal "trend intact" check that passes the trade through.
                // RSI cap is 78 here (not 70): in a strong bull, RSI 70-78 is normal momentum,
                // not overextension. The MTF ≥80% gate already filters weak/choppy setups.
                // WEAK_BULL_MTF_TREND_ENTRY_DISABLED (2026-09-24, user-approved): consistent replay loser
                // (19d/45d intrabar: -12.8/-26.4; also negative in earlier replays). Entries only.
                boolean mtfTrendEntryDisabled = config != null && config.isWeakBullMtfTrendEntryDisabled();
                if (highMtfConfidence && positionQty == 0 && history.size() >= 20 && !mtfTrendEntryDisabled) {
                    double sma20 = history.stream().skip(history.size() - 20).mapToDouble(d -> d).average().orElse(0);
                    double rsi = RSIStrategy.calculateRSI(history, 14);
                    // RSI window 38-72: avoids deep oversold (RSI<38 = momentum collapse)
                    // and extreme extension (RSI>72), covers the full normal bull range.
                    if (currentPrice > sma20 && rsi >= 38.0 && rsi <= 72.0) {
                        activeStrategy = "MTF Trend Entry (Weak Bull)";
                        logger.info("{}: WEAK_BULL high-MTF trend entry — price ${} above SMA-20 ${}, RSI {}",
                            symbol, String.format("%.2f", currentPrice), String.format("%.2f", sma20),
                            String.format("%.1f", rsi));
                        yield new TradingSignal.Buy(String.format(
                            "WEAK_BULL MTF entry: price above SMA-20 (%.2f > %.2f), RSI=%.1f",
                            currentPrice, sma20, rsi));
                    } else {
                        logger.info("{}: WEAK_BULL MTF entry blocked — price ${} vs SMA-20 ${}, RSI {} (need price>SMA, RSI 38-72)",
                            symbol, String.format("%.2f", currentPrice), String.format("%.2f", sma20),
                            String.format("%.1f", rsi));
                    }
                }
                yield new TradingSignal.Hold("WEAK_BULL: waiting for entry setup");
            }
            case WEAK_BEAR -> {
                // FIX: RSI mean-reversion on inverse ETFs (SH, PSQ, SQQQ) gives backwards signals.
                // RSI<30 on SH means the market has been RISING (inverse ETF fell) — wrong time to buy.
                // Use MACD for all symbols in bear regime: it reads trend direction correctly on both
                // regular stocks AND inverse ETFs.
                //
                // Tier 3.8 strict mode: in WEAK_BEAR, only manage existing longs — don't open new
                // ones on a non-momentum asset. MACD can fire a BUY on a counter-trend bounce that
                // historically hasn't paid here. If the user disables strict mode, fall back to the
                // old behaviour (MACD for all positionQty values).
                // Inverse ETFs profit from market decline — bypass the long-only strict routing.
                // SH/PSQ/RWM/SQQQ are in bearishSymbols, not momentumAssets, so without this
                // bypass they'd always be blocked as "non-momentum" in WEAK_BEAR.
                boolean isInverseEtf = inverseEtfAssets.contains(symbol);
                if (isInverseEtf && positionQty == 0) {
                    // Low-VIX WEAK_BEAR (calm breadth-weak market): inverse ETFs move slowly —
                    // 0.20 MACD threshold never fires. Use 0.10 when VIX < 16; keep 0.20 for
                    // genuine high-volatility bear markets where momentum is strong.
                    double currentVix = latestVix > 0 ? latestVix : 20.0;
                    double inverseEtfThreshold = currentVix < 16.0 ? 0.10 : 0.20;
                    activeStrategy = "MACD (Inverse ETF, Weak Bear)";
                    yield trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, inverseEtfThreshold));
                }
                if (positionQty == 0 && weakBearRestricted(symbol)) {
                    gates.add(StrategyGate.WEAK_BEAR_STRICT);
                    activeStrategy = "Bear Block (Weak Bear, strict)";
                    yield new TradingSignal.Hold("WEAK_BEAR strict — no new longs on non-momentum asset");
                }
                // Stricter MACD threshold (0.20) for NEW entries in WEAK_BEAR to filter counter-trend
                // bounces (IWM Jul 15 2026: bought on 0.10 threshold, lost money in declining market).
                // Exceptions — use 0.10 (same as position management) for:
                //   1. Safe havens (GLD, TLT, XLU, SLV): these naturally rally during bear markets,
                //      so they're not going against the regime — they're aligned with it.
                //   2. High-MTF-confidence momentum (>70%): multi-timeframe agreement is strong
                //      enough to override the conservative gate for momentum names like XLE.
                boolean isSafeHaven = safeHavenAssets.contains(symbol);
                boolean useRelaxed = positionQty == 0 && (isSafeHaven || highMtfConfidence);
                double weakBearThreshold = (!useRelaxed && positionQty == 0) ? 0.20 : 0.10;
                activeStrategy = useRelaxed
                    ? (isSafeHaven ? "MACD (Safe Haven, Weak Bear)" : "MACD (MTF-Confirmed, Weak Bear)")
                    : "MACD Trend (Weak Bear)";
                yield trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, weakBearThreshold));
            }
            case RANGE_BOUND -> {
                // ── Strategy competition in RANGE_BOUND ─────────────────────────
                // Run two strategies per symbol and take the first BUY signal.
                // Single-strategy selection produces 0 signals on flat days where one
                // strategy has nothing to say but another does.
                if (isMomentumAsset) {
                    // Momentum assets: MACD trend first (their primary driver is momentum).
                    // VIX-adaptive threshold: 0.12 at VIX<15 (calm market), 0.20 otherwise.
                    double rangeBoundThreshold = latestVix < 15.0 ? 0.12 : 0.20;
                    activeStrategy = "MACD Trend (Range, Momentum Asset)";
                    var macdSignal = rsiFilteredBuy(
                        trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, rangeBoundThreshold)),
                        history, symbol, positionQty);
                    if (!(macdSignal instanceof TradingSignal.Hold)) yield macdSignal;

                    // MACD says HOLD — momentum asset pulled back. Try mean reversion:
                    // if price is below its 20-day SMA by 2σ, a bounce back to the mean
                    // is tradeable even on a normally-trending name (NVDA/GLD/XLE all
                    // mean-revert within their longer-term uptrends during flat markets).
                    activeStrategy = "Mean Reversion (Range, Fallback)";
                    yield trace(StrategyGate.Family.MEAN, meanReversionStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history));
                }
                // Non-momentum assets: Mean Reversion first (sideways oscillation is their regime).
                activeStrategy = "Mean Reversion";
                var mrSignal = trace(StrategyGate.Family.MEAN, meanReversionStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history));
                if (!(mrSignal instanceof TradingSignal.Hold)) yield mrSignal;

                // Mean reversion not at lower band — try MACD trend as second strategy.
                // Uses 0.15 threshold (between default 0.10 and strict 0.20): these are not
                // momentum assets so we need stronger confirmation than for momentum names,
                // but the 0.20 threshold is too strict in a calm low-VIX market.
                activeStrategy = "MACD Trend (Range, Fallback)";
                yield rsiFilteredBuy(
                    trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history, 0.15)),
                    history, symbol, positionQty);
            }
            case HIGH_VOLATILITY -> {
                // FIX: In high volatility, only manage exits — no new entries.
                // Mean Reversion on inverse ETFs in volatile bear markets also gives backwards signals.
                // If holding a position, use MACD to detect exits. Otherwise block new entries.
                activeStrategy = "MACD Exit Only (HighVol)";
                if (positionQty > 0) {
                    yield trace(StrategyGate.Family.MACD, macdStrategy.evaluateWithHistory(symbol, currentPrice, positionQty, history));
                }
                yield new TradingSignal.Hold("High volatility — no new entries");
            }
        };

        logger.info("strategy_candidate regime={} strategy={} action={}",
            regime, activeStrategy, signal.toAction());

        return enforceEntryRules(signal, symbol, regime);
    }

    /**
     * Confidence (0.0-1.0) of the most recent evaluate() call's returned signal, when one
     * naturally exists; a neutral 0.5 otherwise. See the field's own comment for why this isn't
     * invented for strategies that don't have a natural confidence number.
     */
    public double getLastSignalConfidence() {
        return lastSignalConfidence;
    }

    /** Fixed vocabulary only. Never persist the raw reason or a symbol in cycle aggregates. */
    public static String decisionCode(TradingSignal signal) {
        String r = java.util.Objects.toString(signal.reason(), "");
        if (signal instanceof TradingSignal.Sell)
            return r.equals("Multi-timeframe SELL signal") ? "DEC_MTF_SELL" : "DEC_STRATEGY_SELL";
        if (!(signal instanceof TradingSignal.Hold)) return "DEC_BUY";
        if (r.equals("Multi-timeframe HOLD")) return "DEC_MTF_HOLD";
        if (r.equals("MTF data unavailable")) return "DEC_MTF_UNAVAILABLE";
        if (r.equals("Timeframes not aligned")) return "DEC_MTF_ALIGNMENT";
        if (r.startsWith("MTF gradient veto")) return "DEC_MTF_VETO";
        if (r.startsWith("E2:")) return "DEC_INTRADAY_CONFIRMATION";
        if (r.startsWith("ORB:")) return "DEC_ORB_VETO";
        if (r.startsWith("Downtrend")) return "DEC_TREND_VETO";
        if (r.startsWith("Low volume")) return "DEC_VOLUME_VETO";
        if (r.startsWith("Intraday down")) return "DEC_INTRADAY_VETO";
        if (r.startsWith("MACD BUY filtered")) return "DEC_RSI_VETO";
        if (r.startsWith("Momentum close")) return "DEC_MOMENTUM_WAIT";
        if (r.startsWith("Insufficient history")) return "DEC_HISTORY";
        if (r.startsWith("Error:")) return "DEC_ERROR";
        return "DEC_STRATEGY_HOLD";
    }

    public String getActiveStrategy() {
        return activeStrategy;
    }

    /**
     * Gates any BUY signal from MACD with an RSI check.
     * RSI > 65: move is already extended — entering here means buying near a short-term peak,
     *           which the 1% stop will hit on the very next daily retrace.
     * RSI < 35: momentum is broken — MACD crossover in a downtrend is a false signal.
     * The sweet spot 35–65 is where MACD trend-following entries have positive expectancy.
     * Has no effect on SELL or HOLD signals, or on exits (positionQty > 0).
     */
    private TradingSignal rsiFilteredBuy(TradingSignal signal, List<Double> history,
                                         String symbol, double positionQty) {
        return rsiFilteredBuy(signal, history, symbol, positionQty, 65.0);
    }

    private TradingSignal rsiFilteredBuy(TradingSignal signal, List<Double> history,
                                         String symbol, double positionQty, double rsiUpperBound) {
        if (!(signal instanceof TradingSignal.Buy) || positionQty > 0) return signal;
        double rsi = RSIStrategy.calculateRSI(history, 14);
        if (rsi > rsiUpperBound) {
            gates.add(StrategyGate.MACD_RSI_HIGH);
            logger.info("{}: MACD BUY blocked — RSI extended ({} > {}, don't chase)",
                symbol, String.format("%.1f", rsi), String.format("%.0f", rsiUpperBound));
            return new TradingSignal.Hold(String.format("MACD BUY filtered: RSI extended (%.1f > %.0f)", rsi, rsiUpperBound));
        }
        if (rsi < 35.0) {
            gates.add(StrategyGate.MACD_RSI_LOW);
            logger.info("{}: MACD BUY blocked — RSI weak ({} < 35, momentum not confirmed)",
                symbol, String.format("%.1f", rsi));
            return new TradingSignal.Hold(String.format("MACD BUY filtered: RSI too weak (%.1f < 35)", rsi));
        }
        // RSI direction: only block when RSI has dropped sharply (>3 pts) in RANGE_BOUND.
        // In trending markets RSI oscillates bar-to-bar and a mild tick-down is normal noise,
        // not a signal of exhaustion. Only meaningful in mean-reversion / range conditions
        // where a fading bounce is the main risk. Tolerance raised to 3pt to avoid
        // filtering valid MACD entries on normal daily bar fluctuation.
        if (history.size() >= 16 && currentRegime == com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND) {
            double prevRsi = RSIStrategy.calculateRSI(history.subList(0, history.size() - 1), 14);
            if (rsi < prevRsi - 3.0) {
                gates.add(StrategyGate.MACD_RSI_FADING);
                logger.info("{}: MACD BUY blocked — RSI fading in RANGE_BOUND ({} < prev {} − 3)",
                    symbol, String.format("%.1f", rsi), String.format("%.1f", prevRsi));
                return new TradingSignal.Hold(
                    String.format("MACD BUY filtered: RSI fading in range (%.1f, was %.1f)", rsi, prevRsi));
            }
        }
        return signal;
    }

    /**
     * Detect downtrend to block BUY signals on falling stocks.
     * Returns true when EITHER of:
     *  - Short-term (10-bar): price below declining 10-SMA
     *  - Medium-term (20-bar): price below declining 20-SMA
     *
     * This catches both recent pullbacks AND sustained multi-week downtrends
     * where lagging indicators (MACD, SMA50) still look bullish.
     */
    /** Overload for tests — uses last close as live price. */
    boolean isShortTermDowntrend(List<Double> closes) {
        return isShortTermDowntrend(closes, closes.isEmpty() ? 0.0 : closes.get(closes.size() - 1));
    }

    boolean isShortTermDowntrend(List<Double> closes, double livePrice) {
        return isShortTermDowntrend(closes, livePrice, null);
    }

    private TradingSignal.Hold breakoutVeto(String symbol, double price) throws Exception {
        // Use settled daily history, not the still-forming volume of the breakout minute.
        var history = DecisionCycle.history(client.getMarketHistory(symbol, 100), "1Day");
        if (history == null || history.size() < 52) return new TradingSignal.Hold("ORB: missing trend evidence");
        var window = history.subList(history.size() - 52, history.size());
        java.time.Instant last = null;
        for (var bar : window) {
            if (bar == null || bar.timestamp() == null || (last != null && !bar.timestamp().isAfter(last))
                    || !Double.isFinite(bar.close()) || bar.close() <= 0 || bar.volume() <= 0) {
                return new TradingSignal.Hold("ORB: invalid daily history");
            }
            last = bar.timestamp();
        }
        if (isShortTermDowntrend(window.stream().map(Bar::close).toList(), price, last))
            return new TradingSignal.Hold("ORB: downtrend");
        if (!isVolumeConfirming(window.stream().mapToLong(Bar::volume).boxed().toList()))
            return new TradingSignal.Hold("ORB: low volume");
        double previous = window.getLast().close();
        if ((price - previous) / previous * 100.0 < -0.50)
            return new TradingSignal.Hold("ORB: intraday decline");
        return null;
    }

    private boolean fallingBelow20(List<Double> closes, double price) {
        int n = closes.size();
        double current = smaOf(closes,n-20,n);
        return price < current && current < smaOf(closes,n-21,n-1);
    }

    private boolean isShortTermDowntrend(List<Double> closes, double livePrice, java.time.Instant historyThrough) {
        if (closes.size() < 22) {
            return false;
        }

        int size = closes.size();

        // ---- 20-bar SMA check (medium-term) ----
        // Require BOTH: price below declining SMA-20. A post-earnings dip (e.g. AMD -7% day after
        // earnings) can push price below the 10-day SMA while the stock remains above its 20-day SMA
        // — that is a healthy correction in an uptrend, not a downtrend. The 10-bar check was
        // removed because it false-fires on 2-week pullbacks and blocks valid post-earnings bounces.
        double sma20Current = smaOf(closes, size - 20, size);
        double sma20Previous = smaOf(closes, size - 21, size - 1);
        boolean mediumTermDown = fallingBelow20(closes,livePrice);

        if (mediumTermDown) {
            logger.info("trend_veto=BELOW_DECLINING_SMA20 price={} sma={} previous_sma={} history_through={} bars={}",
                livePrice, sma20Current, sma20Previous, historyThrough, size);
            return true;
        }

        // ---- 50-bar SMA check (macro trend) ----
        // Any stock trading below its 50-bar SMA is in a macro downtrend regardless of short-term bounces.
        if (size >= 50) {
            double sma50 = smaOf(closes, size - 50, size);
            if (livePrice < sma50) {
                logger.info("trend_veto=BELOW_SMA50 price={} sma={} history_through={} bars={}",
                    livePrice, sma50, historyThrough, size);
                return true;
            }
        }

        return false;
    }

    /**
     * Returns true if the last bar's volume is sufficient to confirm a BUY signal.
     * Low-volume breakouts and rallies frequently fail — require last bar ≥ 70% of
     * the 20-bar average (excluding last bar to avoid partial-day skew).
     */
    private boolean validVolumeWindow(List<Long> volumes) {
        int n = volumes.size();
        return n >= 21 && volumes.subList(n-21,n).stream().allMatch(v -> v != null && v > 0);
    }

    private boolean isVolumeConfirming(List<Long> volumes) {
        if (!validVolumeWindow(volumes)) return false;

        int last = volumes.size() - 1;
        int avgStart = Math.max(0, last - 20);
        double sum = 0;
        for (int i = avgStart; i < last; i++) sum += volumes.get(i);
        double avgVolume = (double) sum / (last - avgStart);

        if (avgVolume <= 0) return false;

        long lastVolume = volumes.get(last);
        boolean confirming = lastVolume >= avgVolume * 0.70;
        if (!confirming) {
            // SLF4J uses "{}" placeholders, not Python-style "{:.2f}" — the old format string
            // left the ratio argument unsubstituted (printed literally, value silently dropped).
            logger.debug("Low volume: last={} avg={} ratio={}",
                lastVolume, (long) avgVolume,
                String.format("%.2f", avgVolume > 0 ? lastVolume / avgVolume : 0.0));
        }
        return confirming;
    }

    /** Average of closes[from..to) */
    private double smaOf(List<Double> closes, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) sum += closes.get(i);
        return sum / (to - from);
    }


    public MarketRegime getCurrentRegime() {
        return currentRegime;
    }

    public String getCurrentRegimeString() {
        return currentRegime.toString();
    }

    /** Consume a scalp daily slot + start the symbol cooldown once a ScalpBuy was really executed. */
    public void commitScalpEntry(String symbol) {
        if (scalpStrategy != null) scalpStrategy.commitEntry(symbol);
    }

    /**
     * Lightweight scalp-only evaluation — calls ScalpStrategy directly, skipping MTF/regime analysis.
     * Used by the scalp-priority scan in ProfileManager to check high-liquidity symbols every cycle.
     */
    public TradingSignal evaluateScalpOnly(String symbol, double currentPrice, double positionQty) {
        return evaluateScalpOnly(symbol, currentPrice, positionQty, currentRegime);
    }

    public TradingSignal evaluateScalpOnly(String symbol, double currentPrice, double positionQty, MarketRegime regime) {
        gates.clear();
        lastAudit = null;
        if (scalpStrategy == null) return new TradingSignal.Hold("Scalp disabled");
        return enforceEntryRules(scalpStrategy.evaluate(symbol, currentPrice, positionQty), symbol, regime);
    }
}
