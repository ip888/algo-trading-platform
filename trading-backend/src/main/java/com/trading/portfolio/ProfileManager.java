package com.trading.portfolio;

import com.trading.api.model.Bar;
import com.trading.api.model.LiveBarQuality;
import com.trading.api.model.Position;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.function.Supplier;
import com.trading.ai.AnomalyDetector;
import com.trading.ai.RiskPredictor;
import com.trading.ai.SentimentAnalyzer;
import com.trading.ai.SignalPredictor;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.PDTRejectedException;
import com.trading.analysis.MarketAnalyzer;
import com.trading.config.Config;
import com.trading.earnings.EarningsCalendarService;
import com.trading.filters.MarketHoursFilter;
import com.trading.filters.VolatilityFilter;
import com.trading.persistence.TradeDatabase;
import com.trading.protection.PDTProtection;
import com.trading.risk.CircuitBreakerState;
import com.trading.risk.PostLossCooldownTracker;
import com.trading.risk.RiskManager;
import com.trading.risk.PortfolioRiskManager;
import com.trading.risk.TradePosition;
import com.trading.analysis.MarketRegimeDetector;
import com.trading.analysis.EntryRegimePolicy;
import com.trading.analysis.DecisionCycle;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.strategy.StrategyManager;
import com.trading.strategy.ExpectedValueEngine;
import com.trading.strategy.EtfEconomics;
import com.trading.strategy.RankedUniverse;
import com.trading.strategy.SymbolSelector;
import com.trading.strategy.TradingProfile;
import com.trading.strategy.TradingSignal;
import com.trading.execution.SmartOrderTypeSelector;
import com.trading.execution.SmartOrderTypeSelector.OrderContext;
import com.trading.testing.TestModeSimulator;
import com.trading.websocket.TradingWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Manages trading operations for a single profile in a dedicated thread.
 * Each ProfileManager has isolated resources to prevent race conditions.
 */
public class ProfileManager implements Runnable {
    private static final Logger logger = LoggerFactory.getLogger(ProfileManager.class);
    /** Cycle interval: read from profile-specific env var, default 30s for MAIN, 45s for others. */
    private final Duration sleepDuration;
    private static final Duration SLEEP_DURATION = Duration.ofSeconds(30); // fallback
    
    private final TradingProfile profile;
    private final double capital;
    
    // Isolated resources (not shared between profiles)
    private final PortfolioManager portfolio;
    private final RiskManager riskManager;
    private final PortfolioRiskManager portfolioRiskManager;
    private final SymbolSelector symbolSelector;
    private final MarketRegimeDetector regimeDetector;
    private boolean entryRegimeUnknown;
    private MarketRegimeDetector.VolatilitySource scanSource;
    private final com.trading.autonomous.AdaptiveParameterManager adaptiveManager;
    private final com.trading.exits.ExitStrategyManager exitStrategyManager;
    private final com.trading.exits.Phase2ExitStrategies phase2ExitStrategies;
    private final com.trading.analysis.CorrelationCalculator correlationCalculator;
    private final com.trading.portfolio.PortfolioRebalancer portfolioRebalancer;
    
    // Phase 3 Features
    private final com.trading.scoring.MLEntryScorer mlEntryScorer;
    private final com.trading.exits.TrailingTargetManager trailingTargetManager;
    private final com.trading.sizing.AdaptivePositionSizer adaptivePositionSizer;
    private final com.trading.exits.TimeDecayExitManager timeDecayExitManager;
    private final com.trading.exits.MomentumAccelerationDetector momentumDetector;
    private final com.trading.analysis.MarketBreadthAnalyzer marketBreadthAnalyzer;
    private final com.trading.analysis.VolumeProfileAnalyzer volumeProfileAnalyzer;
    private final com.trading.health.PositionHealthScorer healthScorer;
    private final com.trading.execution.SmartOrderRouter smartOrderRouter;
    private final SmartOrderTypeSelector orderTypeSelector;
    private final com.trading.lending.StockLendingTracker lendingTracker;
    private final com.trading.options.OptionsStrategyManager optionsManager;
    // Full BUY sizing pipeline — extracted from handleBuy() 2026-08-30 (see its class Javadoc).
    private final PositionSizer positionSizer;
    // Every position-exit path (risk exits, profit targets, trailing stop, EOD flatten, urgent
    // retry queue, excess-position cleanup) — extracted from handleSell()/checkAllPositionsFor*()
    // 2026-08-30 (see its class Javadoc for what stayed here and why).
    private final ExitEvaluator exitEvaluator;
    // Every pre-sizing BUY gate (cooldowns, PDT, VIX/regime guards, AI filters, etc.) —
    // extracted from handleBuy() 2026-08-30 (see its class Javadoc for what stayed here and why).
    private final EntryEvaluator entryEvaluator;

    // Shared resources (thread-safe)
    private final ResilientBrokerClient client;
    private final StrategyManager strategyManager;
    private final MarketHoursFilter marketHoursFilter;
    private final VolatilityFilter volatilityFilter;
    private final MarketAnalyzer marketAnalyzer;
    private final TradeDatabase database;
    private final PDTProtection pdtProtection;
    private final Config config;
    private final TestModeSimulator testSimulator;
    
    // AI Components (optional - graceful degradation if null)
    private final SentimentAnalyzer sentimentAnalyzer;
    private final SignalPredictor signalPredictor;
    private final AnomalyDetector anomalyDetector;
    private final RiskPredictor riskPredictor;
    
    // Self-healing components
    private final com.trading.autonomous.ErrorDetector errorDetector;
    private final com.trading.autonomous.ConfigSelfHealer configSelfHealer;
    
    // Daily profit target tracking
    private double todayPnL = 0.0;
    private java.time.LocalDate lastResetDate = java.time.LocalDate.now();

    // ════════════════════════════════════════════════════════════════════════════════════
    // RISK/COORDINATION STATE — formerly ~20 `static` fields directly on this class,
    // converted to instance state 2026-08-30, then extracted into RiskGate the same day as
    // the first step of splitting this file up. See RiskGate's class Javadoc for the full
    // "why static, why not anymore, why a separate class" history — repeating it at every
    // call site isn't useful, but the short version: that state used to coordinate two
    // concurrent ProfileManager instances (MAIN + EXPERIMENTAL), this deployment runs
    // exactly one, and keeping the coordination state directly on this god-object made it
    // easy to lose track of (see the correlation-cap stub found during the same session's
    // audit — this class had already grown too large to read in one pass).
    // ════════════════════════════════════════════════════════════════════════════════════
    private final RiskGate riskGate = new RiskGate();

    // Scalp override: non-null while handleBuy is executing for a ScalpBuy signal.
    // Carries [stopLossPercent, takeProfitPercent] to bypass the profile's swing-trade targets.
    // Cleared in a finally block — never bleeds into subsequent normal entries.
    private Double[] scalpOverrides = null;

    public java.util.Map<String, String> getUrgentExitQueue() {
        return riskGate.urgentExitQueueForDashboard();
    }

    // Guard against silently reintroducing multi-instance state sharing (see RiskGate's class
    // Javadoc). Not a hard limit — the bot can still technically run several instances — but a
    // loud, impossible-to-miss log line beats a silent behavior change if BROKERS ever grows a
    // second entry again.
    private static final java.util.concurrent.atomic.AtomicInteger activeInstanceCount =
        new java.util.concurrent.atomic.AtomicInteger(0);

    // Current market state (updated each cycle, used by profit target checks)
    private volatile double latestVix = 15.0;
    private volatile MarketRegime latestRegime = MarketRegime.RANGE_BOUND;
    private String sessionRiskAccountId;
    private volatile double latestEquity = 0.0;

    // Hard cap: at most 1 open DB entry per symbol per broker.
    // Prevents adding to a losing position when the same MACD signal fires again
    // (IWM×2 and SMH×2 on Jul 13 2026 each doubled the loss on declining positions).
    private static final int MAX_OPEN_ENTRIES_PER_SYMBOL = 1;

    // PDT circuit breaker: skip sell attempts for the rest of the cycle after a 403 rejection.
    // Lives on RiskGate (staticPdtBlockedUntil) since 2026-08-30 — see ExitEvaluator's Javadoc —
    // so this ProfileManager's one remaining read/write site and ExitEvaluator's several stay in sync.

    private volatile boolean running = true;
    private final String brokerName;
    // Owned by the profile thread. One aggregate DB update per cycle, never one per symbol.
    private int evaluatedSymbols, holdDecisions, missingBars, staleBars, symbolErrors;

    // Diagnostic cache only. Never fetch data or place an order on behalf of a dashboard poll.
    private static final java.util.Map<String, Bar> scanPrices = new java.util.concurrent.ConcurrentHashMap<>();

    public static Optional<Bar> recentScanPrice(String symbol) {
        return Optional.ofNullable(scanPrices.get(symbol)).filter(LiveBarQuality::usable);
    }

    // Per profile, for scan ordering only. Never reuse a price to evaluate a
    // signal or submit an entry. Tests may bypass field initializers.
    private Map<String, Bar> rankingBars = new HashMap<>();
    private Map<String, Instant> fractionalAt = new HashMap<>();
    private int historyReads;
    private final DecisionCycle.Cursor entryEvents = new DecisionCycle.Cursor(Instant.now());
    private DecisionCycle entryCycle;
    private SessionBars sessionBars = SessionBars.EMPTY;
    private final com.trading.strategy.RankedUniverse engineUniverse = new com.trading.strategy.RankedUniverse();
    private com.trading.strategy.RankedUniverse.Snapshot engineSnapshot;

    private Optional<Bar> entryBar(String symbol, String stage) {
        if (entryCycle == null) {
            var legacy = scanBar(symbol, false);
            return acceptLiveBar(symbol, legacy.orElse(null), stage) ? legacy : Optional.empty();
        }
        if (!entryCycle.ready()) return Optional.empty();
        // Read a bounded tail once. Keep the whole cycle on its original time frontier.
        var bars = sessionBars == null ? null : sessionBars.minutes().get(symbol);
        if (bars == null || bars.isEmpty()
                || LiveBarQuality.assess(bars.getLast(),Instant.now()) != LiveBarQuality.FRESH) {
            // Keep the existing per-symbol read on a missing/stale batch. Never reuse a prior price.
            bars = client.getBars(symbol, "1Min", 6);
            if (sessionBars != null && sessionBars != SessionBars.EMPTY) observed("SCAN_SINGLE_READ");
        }
        var event = entryCycle.next(symbol, bars, Instant.now(), entryEvents);
        observed("EVENT_" + event.outcome().name());
        switch (event.outcome()) {
            case WAIT_BAR -> missingBars++;
            case STALE_BAR, INVALID_BAR -> staleBars++;
            case NEW_BAR -> {
                if (acceptLiveBar(symbol, event.bar(), stage)) return Optional.of(event.bar());
            }
            case REPEATED -> { }
        }
        if (event.outcome() != DecisionCycle.Outcome.REPEATED) {
            if (rankingBars != null) rankingBars.remove(symbol);
            scanPrices.remove(symbol);
        }
        return Optional.empty();
    }

    Optional<Bar> scanBar(String symbol, boolean held) {
        var latest = client.getLatestBar(symbol);
        var quality = LiveBarQuality.assess(latest.orElse(null), Instant.now());
        // No extra history reads for held positions or malformed observations.
        if (held || (quality != LiveBarQuality.STALE && quality != LiveBarQuality.MISSING)
                || historyReads >= 2 || Thread.currentThread().isInterrupted()) return latest;
        historyReads++;
        try {
            var bars = client.getBars(symbol, "1Min", 1);
            var recovered = LiveBarQuality.completedMinute(bars, Instant.now());
            if (recovered != null && !Thread.currentThread().isInterrupted()) {
                observed("SCAN_MINUTE_RECOVERED");
                return Optional.of(recovered);
            }
        } catch (RuntimeException unavailable) {
            // Retain the original rejection and let the remaining scan proceed.
        }
        return latest;
    }

    private boolean acceptLiveBar(String symbol, Bar bar, String stage) {
        Instant now = Instant.now();
        var quality = LiveBarQuality.assess(bar, now);
        if ("analysis".equals(stage) || "scalp".equals(stage)) {
            if (rankingBars == null) rankingBars = new HashMap<>();
            if (quality == LiveBarQuality.FRESH) rankingBars.put(symbol, bar);
            else rankingBars.remove(symbol);
            if (quality == LiveBarQuality.FRESH) scanPrices.put(symbol, bar);
            else scanPrices.remove(symbol);
        }
        if (quality == LiveBarQuality.FRESH) return true;
        observed(stage.toUpperCase(Locale.ROOT) + "_" + quality);
        if (quality == LiveBarQuality.MISSING) missingBars++;
        else staleBars++;
        logger.warn("{} {} {} stage={} reason={} bar_time={} checked_at={}", profile.name(), symbol,
            bar == null ? "missing latest bar" : "latest bar rejected", stage, quality,
            bar == null ? null : bar.timestamp(), now);
        return false;
    }

    private static final java.time.ZoneId EOD_ET = java.time.ZoneId.of("America/New_York");
    private static final java.time.LocalTime REGULAR_OPEN = java.time.LocalTime.of(9, 30);
    private static final java.time.LocalTime REGULAR_CLOSE = java.time.LocalTime.of(16, 0);
    record EodSession(Instant open, Instant close, Instant deadline) {}
    // Profile-thread-owned calendar cache. Null = unknown; Optional.empty = confirmed closed date.
    private java.time.LocalDate eodCalendarDate;
    private volatile Optional<EodSession> eodCalendar;

    /** Read the existing calendar snapshot without starting a calendar or broker request. */
    public Optional<Instant> cachedObservationClose(Instant now) {
        var cached = eodCalendar;
        if (cached == null) return Optional.empty();
        return cached.filter(s -> !now.isBefore(s.open()) && now.isBefore(s.close())).map(EodSession::close);
    }
    private Instant nextEodCalendarAttempt;
    private Instant eodClockValidUntil;
    private Instant eodClockClose;
    private java.time.LocalDate eodPostCloseDate;
    private Instant nextEodPostCloseCheck;
    private String eodPostCloseOutcome;

    private int buys, sells, attempts;
    private String cycleOutcome = "SCANNED";
    private String releaseCandidate = "NOT_TESTED";
    private record EntryCheck(Instant at, String state) {}
    private volatile EntryCheck lastEntryCheck;
    private List<String> reasons = new ArrayList<>();

    // No cross-cycle cache. A later fill cannot clear a warning about another position.
    private boolean coverUnknown;
    private Instant nextBracketAudit;
    private int bracketCursor;
    private List<Position> auditInventory;
    private Set<String> earlyRiskChecked = new HashSet<>();
    private boolean riskScanIncomplete;
    private boolean unverifiedSubmission;
    private List<Position> reconciledInventory;

    enum StopCheck { OBSERVED, UNVERIFIED, UNKNOWN }

    static StopCheck inspectStops(List<Position> positions, Supplier<JsonNode> readOrders) {
        if (positions == null || positions.isEmpty()) return StopCheck.UNKNOWN;
        try {
            var orders = readOrders.get();
            if (orders == null || !orders.isArray() || orders.size() >= 500) return StopCheck.UNKNOWN;
            var symbols = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            for (var p : positions) {
                if (p == null || p.symbol() == null || p.symbol().isBlank()
                        || !p.isConfirmedLong() || !symbols.add(p.symbol())) return StopCheck.UNKNOWN;
                if (!com.trading.monitoring.PositionProtectionAuditor.hasSufficientBrokerStop(
                        orders, p.symbol(), p.quantity())) return StopCheck.UNVERIFIED;
            }
            return StopCheck.OBSERVED;
        } catch (RuntimeException unavailable) {
            return StopCheck.UNKNOWN;
        }
    }

    void noteCoverage(StopCheck status) {
        if (status == StopCheck.OBSERVED || coverUnknown) return;
        coverUnknown = true;
        observed(status == StopCheck.UNKNOWN ? "STOP_AUDIT_UNKNOWN" : "STOP_AUDIT_UNVERIFIED");
        logger.error("Stop coverage unconfirmed. New entries withheld for this cycle.");
        try {
            TradingWebSocketHandler.broadcastActivity(
                    "Stop coverage unconfirmed. Check broker orders. Existing exit checks remain active.", "ERROR");
        } catch (RuntimeException ignored) {
            logger.warn("Could not broadcast stop warning");
        }
    }

    StopCheck inspectLocalStops(List<Position> positions) {
        if (positions == null || positions.isEmpty()) return StopCheck.UNKNOWN;
        try {
            var orders = client.getOpenOrders(null);
            var status = inspectStops(positions, () -> orders);
            if (status != StopCheck.OBSERVED) return status;
            for (var p : positions) {
                if (!Double.isFinite(ExitEvaluator.verifiedMark(p))) return StopCheck.UNKNOWN;
                var local = portfolio.getPosition(p.symbol()).orElse(null);
                if (local == null || !Double.isFinite(local.stopLoss()) || local.stopLoss() <= 0) return StopCheck.UNKNOWN;
                // The original bracket is serialized to cents at submission.
                var floor = BigDecimal.valueOf(local.stopLoss()).setScale(2, java.math.RoundingMode.HALF_UP);
                if (!com.trading.monitoring.PositionProtectionAuditor.hasCoveringBrokerStopAtPrice(
                        orders, p.symbol(), p.quantity(), floor.doubleValue())) return StopCheck.UNVERIFIED;
            }
            return StopCheck.OBSERVED;
        } catch (RuntimeException unavailable) {
            return StopCheck.UNKNOWN;
        }
    }

    private void runLiveRiskScan(String prefix, Instant close, boolean lossOnly) {
        if (earlyRiskChecked == null) earlyRiskChecked = new HashSet<>();
        if (!exitEvaluator.checkAllPositionsForRiskExits(prefix, close, earlyRiskChecked, lossOnly)) {
            riskScanIncomplete = true;
            observed("RISK_SCAN_INCOMPLETE");
        }
    }

    // EOD and urgent retries retain priority. The regular risk manager re-reads the
    // actual long and order book. A missing stop alone never authorizes a sale.
    void checkLocalProtection(String prefix, java.util.function.BooleanSupplier regularMarketOpen) {
        if (!profile.isMainProfile() || !client.hasDurableSellSafety()) return;
        var inventory = reconciledInventory;
        if (inventory != null && inventory.isEmpty() && portfolio.getActivePositionCount() == 0) return;
        auditInventory = inventory;
        noteCoverage(inspectLocalStops(inventory));
        boolean breach = inventory != null && inventory.stream()
                .filter(p -> p != null && p.symbol() != null)
                .anyMatch(p -> portfolio.getPosition(p.symbol()).filter(local ->
                        ExitEvaluator.breached(local, ExitEvaluator.verifiedMark(p), config.getMaxLossPercent())).isPresent());
        if ((breach || coverUnknown) && inventory != null && !inventory.isEmpty() && regularMarketOpen.getAsBoolean()) {
            var close = verifiedUrgentClose();
            if (close != null) {
                runLiveRiskScan(prefix, close, true);
            }
        }
    }

    // Conditional legs can be absent from a flat order list. Collect extra
    // evidence after risk handling, without granting trading permission.
    void describeHeldStop() {
        if (!coverUnknown || auditInventory == null || auditInventory.isEmpty()
                || riskScanIncomplete || unverifiedSubmission) return;
        var now = Instant.now();
        if (eodClockClose == null || eodClockValidUntil == null || !now.isBefore(eodClockValidUntil)
                || !now.plusSeconds(600).isBefore(eodClockClose)
                || (nextBracketAudit != null && now.isBefore(nextBracketAudit))) return;
        try {
            if (!profile.isMainProfile() || !client.hasDurableSellSafety()
                    || !riskGate.urgentExitQueue().isEmpty()) return;
            nextBracketAudit = now.plusSeconds(60);
            var pos = auditInventory.get(Math.floorMod(bracketCursor++, auditInventory.size()));
            if (pos == null || !confirmsWholeBuyPosition(auditInventory,pos.symbol(),pos.quantity())) return;
            var local = portfolio.getPosition(pos.symbol()).orElse(null);
            if (local == null || local.quantity() != pos.quantity()
                    || database.hasPendingExitAmendment(brokerName,pos.symbol())) return;
            var rows = database.openReconciliationLots(brokerName).stream()
                    .filter(row -> pos.symbol().equalsIgnoreCase(row.symbol())).toList();
            if (rows.size() != 1) return;
            var lot = rows.getFirst();
            if (!pos.symbol().equals(lot.symbol()) || lot.quantity() != pos.quantity()
                    || lot.alreadySold() != 0 || lot.exitClientId() != null || lot.observedTargetId() != null
                    || !isCanonicalBuyIdentity(lot.entryClientId()) || !local.entryTime().equals(lot.entryTime())
                    || lot.price() != local.entryPrice() || lot.price() != pos.avgEntryPrice()) return;
            var parent = client.getOrderByClientOrderId(lot.entryClientId());
            if (verifiedBuyFillPrice(parent,lot.entryClientId(),lot.symbol(),lot.quantity()) != lot.price()
                    || !"bracket".equals(parent.path("order_class").textValue())) return;
            String id = parent.path("id").textValue();
            var nested = client.getOrderById(id);
            if (nested == null || !id.equals(nested.path("id").textValue())
                    || verifiedBuyFillPrice(nested,lot.entryClientId(),lot.symbol(),lot.quantity()) != lot.price()
                    || !"bracket".equals(nested.path("order_class").textValue())) return;
            if (matchesHeldStop(nested,local)) observed("STOP_AUDIT_HELD_LINKED");
        } catch (RuntimeException unavailable) {
            logger.debug("Nested bracket evidence unavailable");
        }
    }

    private static boolean matchesHeldStop(JsonNode parent, TradePosition local) {
        var legs = parent.path("legs");
        if (!legs.isArray() || legs.size() != 2 || !Double.isFinite(local.stopLoss())
                || local.stopLoss() <= 0) return false;
        var ids = new HashSet<String>();
        ids.add(parent.path("id").textValue());
        var floor = BigDecimal.valueOf(local.stopLoss()).setScale(2,java.math.RoundingMode.HALF_UP);
        boolean stop = false, target = false;
        for (var leg : legs) {
            String legId = leg.path("id").textValue();
            if (!isCanonicalBuyIdentity(legId) || !ids.add(legId)
                    || !local.symbol().equals(leg.path("symbol").textValue())
                    || !"sell".equals(leg.path("side").textValue())
                    || !exactBuyQuantity(leg.path("qty"),local.quantity())
                    || !exactBuyQuantity(leg.path("filled_qty"),0)
                    || leg.hasNonNull("replaced_by") || leg.hasNonNull("canceled_at")
                    || leg.hasNonNull("failed_at") || leg.hasNonNull("expired_at")) return false;
            if ("stop".equals(leg.path("type").textValue()) && "held".equals(leg.path("status").textValue())
                    && new BigDecimal(leg.path("stop_price").asText("")).compareTo(floor) >= 0) stop = true;
            else if ("limit".equals(leg.path("type").textValue()) && "new".equals(leg.path("status").textValue())
                    && new BigDecimal(leg.path("limit_price").asText("")).compareTo(floor) > 0) target = true;
            else return false;
        }
        return stop && target;
    }

    private final com.trading.ops.ExecutionCalibration executionCosts =
            new com.trading.ops.ExecutionCalibration();

    public void startExecutionCalibration(com.trading.api.AlpacaClient reader) {
        if (testSimulator==null && "alpaca".equalsIgnoreCase(brokerName) && profile.isMainProfile()
                && "https://api.alpaca.markets".equals(config.baseUrl().replaceAll("/+$","")))
            executionCosts.start(reader,database,config.getEngineFrictionBps());
    }

    public String calibrationStatus() { return executionCosts.status(); }

    private double economicCost(String symbol) {
        double configured=config.getEngineFrictionBps();
        return EtfEconomics.inUniverse(symbol) ? executionCosts.friction(configured) : configured;
    }

    // Read at most once per five-minute bucket, on the BUY path only, before funds refresh.
    private ExpectedValueEngine expectancy;
    private Instant expectancyCut;

    private void refreshExpectancy(Instant now) {
        if (testSimulator!=null) return;
        var cut = Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond(),300)*300);
        if (cut.equals(expectancyCut)) return;
        expectancyCut = cut;
        expectancy = null;
        try {
            var rows = database.getClosedTradesBetween(brokerName,cut.minus(Duration.ofDays(90)),cut);
            expectancy = ExpectedValueEngine.before(rows,cut);
        } catch (RuntimeException unavailable) {
            logger.warn("Entry expectancy history unavailable for {}",brokerName);
        }
    }

    private void observeExpectancy(String symbol, MarketRegime regime, double reference, Double limit, double quantity,
                                   double rawStop, double rawTarget) {
        if (testSimulator!=null) return;
        try {
            double price = limit==null ? reference : BigDecimal.valueOf(limit)
                    .setScale(2,java.math.RoundingMode.HALF_UP).doubleValue();
            double stop = BigDecimal.valueOf(rawStop).setScale(2,java.math.RoundingMode.HALF_UP).doubleValue();
            double target = BigDecimal.valueOf(rawTarget).setScale(2,java.math.RoundingMode.HALF_UP).doubleValue();
            var pick = engineSnapshot==null ? null : engineSnapshot.picks().get(symbol);
            if (scalpOverrides==null && pick!=null && pick.current(symbol,regime,Instant.now())
                    && price>stop && stop>0 && target>price) {
                // Diagnostic only. Do not replace an order or a broker-protected floor.
                var alternative = com.trading.exits.AdaptiveExitEngine.open(
                        com.trading.exits.AdaptiveExitEngine.Policy.ADAPTIVE,price,1-stop/price,
                        target/price-1,pick.rangeFraction());
                logger.info("EXIT_COMPARISON symbol={} stop={} target={} range={} candidateStop={} candidateTarget={}",
                        symbol,stop,target,pick.rangeFraction(),alternative.stop(),alternative.target());
            }
            String source = scalpOverrides!=null ? "SCALP" : strategyManager.getActiveStrategy();
            double friction = economicCost(symbol);
            var payoff = com.trading.strategy.SmallAccountEngine.payoff(price,stop,target,quantity,friction);
            if (payoff.isPresent()) {
                var x = payoff.get();
                logger.info("ENTRY_BRACKET symbol={} group={} shares={} riskUsd={} rewardUsd={} breakEvenWinRate={}",
                        symbol,ExpectedValueEngine.key(source,regime),quantity,
                        x.riskUsd(),x.rewardUsd(),x.breakEvenWinRate());
            } else observed("EV_NO_NET_TARGET");
            if (expectancy==null) { observed("EV_UNAVAILABLE"); return; }
            var comparable = expectancy.matched(source,regime,price,stop,target,quantity,friction);
            if (comparable.isPresent()) {
                var m=comparable.get();
                logger.info("BRACKET_EV symbol={} group={} n={} days={} supported={} netBps={} usd={}",
                        symbol,m.group(),m.trades(),m.sessions(),m.supported(),m.netBps(),m.dollars());
                observed(m.supported() ? "EV_MATCHED" : "EV_MATCH_SPARSE");
            } else observed("EV_NO_MATCH");
            var estimate = expectancy.estimate(source,regime,price*quantity,friction);
            if (estimate.isEmpty()) { observed("EV_NO_HISTORY"); return; }
            var e = estimate.get();
            observed(!e.supported() ? "EV_SPARSE" : e.netBps()>0 ? "EV_POSITIVE" : "EV_NONPOSITIVE");
            logger.info("ENTRY_EV symbol={} group={} cut={} n={} days={} supported={} extraBps={} netBps={} usd={}",
                    symbol,e.group(),expectancyCut,e.trades(),e.sessions(),e.supported(),friction,e.netBps(),e.dollars());
        } catch (RuntimeException unavailable) {
            observed("EV_UNAVAILABLE");
        }
    }

    private void observed(String reason) {
        if (reasons == null) reasons = new ArrayList<>();
        reasons.add(reason);
    }

    private void recordCycle(boolean completed) {
        try {
            var end = Instant.now();
            database.recordEvaluationCycle(brokerName, profile.name(), end, completed,
                    evaluatedSymbols, holdDecisions, missingBars, staleBars, symbolErrors,
                    new TradeDatabase.ScanDetail(end, buys, sells, attempts,
                        completed ? cycleOutcome : "CYCLE_ERROR", String.join(",", reasons)));
        } catch (RuntimeException failure) {
            logger.warn("[{}] Could not persist cycle telemetry", profile.name(), failure);
        }
    }

    // Bearish regime persistence: tracks when STRONG_BEAR/WEAK_BEAR was first confirmed
    // during market hours. Inverse ETF entries are blocked until the regime has been bearish
    // for at least BEAR_ENTRY_PERSISTENCE_MINUTES continuous market-hours minutes.
    // Resets to null whenever regime turns non-bearish.
    private java.time.Instant bearishRegimeMarketStart = null;

    // Only continuous bearish observations in this regular session count.
    static Instant bearishStart(Instant prior, Instant now, MarketRegime regime, boolean known, boolean open) {
        if (!known || !open || (regime != MarketRegime.WEAK_BEAR && regime != MarketRegime.STRONG_BEAR))
            return null;
        return prior != null && !prior.isAfter(now)
                && prior.atZone(EOD_ET).toLocalDate().equals(now.atZone(EOD_ET).toLocalDate()) ? prior : now;
    }

    // 2026-11-19: track transitions only (not every cycle while still tripped) so persisting
    // these doesn't spam system_events every ~20s for the duration of a halt -- mirrors
    // HeartbeatMonitor's pause/resume symmetry. See decision_log.md, Nov 19 2026 entry.
    private boolean lastCircuitBreakerTripped = false;
    private boolean lastPortfolioStopLossHalted = false;

    public ProfileManager(
            TradingProfile profile,
            double capital,
            ResilientBrokerClient client,
            StrategyManager strategyManager,
            MarketHoursFilter marketHoursFilter,
            VolatilityFilter volatilityFilter,
            MarketAnalyzer marketAnalyzer,
            TradeDatabase database,
            PDTProtection pdtProtection,
            Config config,
            TestModeSimulator testSimulator,
            SentimentAnalyzer sentimentAnalyzer,
            SignalPredictor signalPredictor,
            AnomalyDetector anomalyDetector,
            RiskPredictor riskPredictor,
            com.trading.autonomous.ErrorDetector errorDetector,
            com.trading.autonomous.ConfigSelfHealer configSelfHealer,
            String brokerName) {
        
        this.profile = profile;
        this.capital = capital;
        this.client = client;
        this.strategyManager = strategyManager;
        this.marketHoursFilter = marketHoursFilter;
        this.volatilityFilter = volatilityFilter;
        this.marketAnalyzer = marketAnalyzer;
        this.database = database;
        this.pdtProtection = pdtProtection;
        this.config = config;
        this.testSimulator = testSimulator;
        this.sentimentAnalyzer = sentimentAnalyzer;
        this.signalPredictor = signalPredictor;
        this.anomalyDetector = anomalyDetector;
        this.riskPredictor = riskPredictor;
        this.errorDetector = errorDetector;
        this.configSelfHealer = configSelfHealer;
        this.brokerName = brokerName;

        // See the "INSTANCE STATE" comment block above the field declarations: the cooldown/
        // held-symbol/circuit-breaker state above used to be static specifically to coordinate
        // multiple concurrent ProfileManager instances, and was converted to instance state on
        // 2026-08-30 because this deployment only ever runs one. If that assumption changes
        // (e.g. BROKERS gains a second entry), each instance now tracks its own state
        // independently — no cross-instance double-buy protection. Fail loud, not silent.
        int nowActive = activeInstanceCount.incrementAndGet();
        if (nowActive > 1) {
            logger.error("⚠️⚠️⚠️ {} ProfileManager instances now active — cross-profile state " +
                "sharing (cooldowns, held symbols, consecutive-loss tracking) was REMOVED in the " +
                "2026-08-30 refactor. Two instances can now independently buy the same symbol with " +
                "no coordination. Do not run multi-broker/multi-profile until this is redesigned " +
                "with an explicit shared coordinator — see ProfileManager.java's INSTANCE STATE " +
                "comment block.", nowActive);
        }

        // Create isolated resources for this profile
        this.symbolSelector = new SymbolSelector(
            profile.bullishSymbols(),
            profile.bearishSymbols(),
            profile.vixThreshold(),
            profile.vixHysteresis()
        );
        
        // Initialize with VIX-based symbol selection
        var initialReading = volatilityFilter.currentObservation();
        var initialSymbols = Double.isFinite(initialReading.vix())
                ? symbolSelector.selectSymbols(initialReading.vix())
                : symbolSelector.selectSymbols(MarketRegime.RANGE_BOUND);
        
        this.portfolio = new PortfolioManager(initialSymbols, capital);
        // Sync existing positions from Alpaca using profile-specific risk settings
        portfolio.syncWithAlpaca(client.getDelegate(), profile.takeProfitPercent(), profile.stopLossPercent());

        // Override sync-time profile defaults with persisted DB stops/TPs/entry-times where available.
        // Without this, every restart silently relaxes stops on fractional positions to the profile
        // default (the META incident: real ~1.5% stop replaced with 2% default after deploy).
        try {
            for (var rec : database.getOpenTradeRecords(brokerName)) {
                var existing = portfolio.getPosition(rec.symbol());
                if (existing.isEmpty()) continue; // sync didn't pick it up — likely closed at broker
                var prev = existing.get();
                var restored = new TradePosition(
                    rec.symbol(), prev.entryPrice(), prev.quantity(),
                    rec.stopLoss(), rec.takeProfit(), rec.entryTime(),
                    prev.entryPrice(), rec.partialExitsExecuted()
                );
                portfolio.setPosition(rec.symbol(), Optional.of(restored));
                logger.info("[{}] Restored persisted stops for {}: SL=${} TP=${} partialMask={}",
                    profile.name(), rec.symbol(),
                    String.format("%.2f", rec.stopLoss()), String.format("%.2f", rec.takeProfit()),
                    rec.partialExitsExecuted());
            }
        } catch (Exception e) {
            logger.warn("[{}] Failed to restore persisted stops from DB: {}", profile.name(), e.getMessage());
        }
        
        // Create adaptive parameter manager for autonomous tuning
        this.adaptiveManager = new com.trading.autonomous.AdaptiveParameterManager(config, database);
        
        // Create advanced position sizer (feeds RiskManager's base Kelly sizing — distinct from
        // the com.trading.portfolio.PositionSizer field below, which is the full handleBuy()
        // sizing pipeline that itself calls a fresh AdvancedPositionSizer for ATR-vol-targeting).
        var advancedPositionSizerForRiskManager = new com.trading.risk.AdvancedPositionSizer(config, database);
        advancedPositionSizerForRiskManager.setAdaptiveManager(adaptiveManager);

        this.riskManager = new RiskManager(capital, advancedPositionSizerForRiskManager);
        // Portfolio stop loss baseline = full account equity at startup (not just this profile's share).
        // Using profile-split capital caused the check to compare full equity vs ~60% of it,
        // making the portfolio stop loss never fire correctly.
        double fullStartupCapital = com.trading.bot.TradingBot.getSessionStartCapital();
        // In multi-broker mode, getSessionStartCapital() returns 0 — use capital directly to avoid
        // inflated baseline (e.g. $1179/0.6 = $1966 ghost baseline that triggers false stop loss).
        double portfolioBaseline = fullStartupCapital > 0 ? fullStartupCapital : capital;
        this.portfolioRiskManager = new PortfolioRiskManager(config, portfolioBaseline);
        this.regimeDetector = new MarketRegimeDetector(client.getDelegate(), config, marketAnalyzer);
        
        // Create enhanced exit and portfolio management components
        this.exitStrategyManager = new com.trading.exits.ExitStrategyManager(config);
        this.phase2ExitStrategies = new com.trading.exits.Phase2ExitStrategies(config);
        this.correlationCalculator = new com.trading.analysis.CorrelationCalculator(client.getDelegate());
        this.portfolioRebalancer = new com.trading.portfolio.PortfolioRebalancer(config, correlationCalculator);
        
        // Create Phase 3 components
        this.mlEntryScorer = new com.trading.scoring.MLEntryScorer(config, marketAnalyzer, sentimentAnalyzer);
        this.trailingTargetManager = new com.trading.exits.TrailingTargetManager(config);
        // Restore trailing-stop state for any positions still open at broker.
        // Without this, a redeploy mid-session resets the multi-level trail to level 0,
        // reverting the stop to entry-time distance and giving back protected gains.
        try {
            var trailingStates = database.loadBotStateWithPrefix("trailing:");
            for (var entry : trailingStates.entrySet()) {
                // key format: "trailing:SYMBOL:broker"
                String[] parts = entry.getKey().split(":", 3);
                if (parts.length == 3 && brokerName.equalsIgnoreCase(parts[2])) {
                    trailingTargetManager.restoreFromEncoded(parts[1], entry.getValue());
                }
            }
        } catch (Exception e) {
            logger.warn("[{}] Failed to restore trailing-target states: {}", profile.name(), e.getMessage());
        }
        this.adaptivePositionSizer = new com.trading.sizing.AdaptivePositionSizer(config);
        this.timeDecayExitManager = new com.trading.exits.TimeDecayExitManager(config);
        this.momentumDetector = new com.trading.exits.MomentumAccelerationDetector(config);
        this.marketBreadthAnalyzer = new com.trading.analysis.MarketBreadthAnalyzer(config);
        this.volumeProfileAnalyzer = new com.trading.analysis.VolumeProfileAnalyzer(config);
        this.healthScorer = new com.trading.health.PositionHealthScorer();
        this.smartOrderRouter = new com.trading.execution.SmartOrderRouter(config, client.getDelegate());
        this.orderTypeSelector = new SmartOrderTypeSelector();
        this.lendingTracker = new com.trading.lending.StockLendingTracker(config);
        this.optionsManager = new com.trading.options.OptionsStrategyManager(config);

        // Full BUY sizing pipeline, extracted from handleBuy() 2026-08-30 — see PositionSizer's
        // class Javadoc for why its result is a sealed type rather than a plain double.
        // getMaxCorrelation is passed by reference rather than duplicated so both this and the
        // separate Tier 2.4 entry-cap gate keep using the same CorrelationCalculator instance.
        this.positionSizer = new PositionSizer(config, database, client, riskManager, mlEntryScorer,
            adaptivePositionSizer, adaptiveManager, anomalyDetector, riskPredictor, sentimentAnalyzer,
            portfolio, riskGate, profile, this::getMaxCorrelation);

        // Every position-exit path, extracted from handleSell()/checkAllPositionsFor*() 2026-08-30
        // — see ExitEvaluator's class Javadoc for what's a same-shape relocation here vs. what
        // deliberately stayed on ProfileManager. latestVix/latestRegime/latestEquity are passed as
        // suppliers (not captured values) so ExitEvaluator always reads this profile's current
        // per-cycle snapshot, exactly like the original code reading the volatile fields directly.
        this.exitEvaluator = new ExitEvaluator(profile, brokerName, config, database, client, portfolio,
            riskGate, exitStrategyManager, phase2ExitStrategies, timeDecayExitManager, trailingTargetManager,
            orderTypeSelector, testSimulator, configSelfHealer, capital,
            () -> latestVix, () -> latestRegime, () -> latestEquity, this::updateDailyPnL);

        // Every pre-sizing BUY gate, extracted from handleBuy() 2026-08-30 — see EntryEvaluator's
        // class Javadoc. todayPnL/bearishRegimeMarketStart are passed as suppliers (not captured
        // values) since both are mutated elsewhere (updateDailyPnL, the regime-tracking block in
        // runTradingCycle) after this constructor runs — a snapshot here would go stale.
        this.entryEvaluator = new EntryEvaluator(profile, config, database, client, portfolio, riskGate,
            pdtProtection, marketHoursFilter, correlationCalculator, sentimentAnalyzer, signalPredictor,
            marketBreadthAnalyzer, mlEntryScorer, volumeProfileAnalyzer,
            () -> todayPnL, () -> bearishRegimeMarketStart);

        // Lazy-init, guarded by a null-check + synchronized block — a leftover of the old
        // cross-profile-singleton pattern from when multiple ProfileManager instances could
        // race to create these. Harmless and still correct with a single instance (the
        // double-checked-locking degrades to "just initialize it once"), so left as-is rather
        // than risk changing behavior for a cosmetic simplification.
        if (riskGate.postLossCooldown() == null) {
            synchronized (ProfileManager.class) {
                if (riskGate.postLossCooldown() == null) {
                    riskGate.setPostLossCooldown(new PostLossCooldownTracker(
                        config.getPostLossCooldownMs(),
                        config.getPostLossCooldownExtendedMs(),
                        2));
                    // Restore cooldown state from DB so restarts don't silently clear active cooldowns
                    restorePostLossCooldownsFromDb(riskGate.postLossCooldown());
                }
            }
        }
        if (riskGate.earningsCalendar() == null) {
            synchronized (ProfileManager.class) {
                if (riskGate.earningsCalendar() == null) {
                    String key = System.getenv("ALPHA_VANTAGE_API_KEY");
                    EarningsCalendarService calendar = new EarningsCalendarService(
                        key == null ? "" : key, config.getEarningsCacheTtlMs());
                    if (!calendar.hasConfiguredSource()) {
                        // Verified 2026-09-25: no key is configured in production, so this calendar never
                        // returns a date — the +/-24h earnings blackout and the pre-earnings exit are INERT.
                        // Earnings gaps are covered instead by (1) EOD flatten (nothing is held overnight) and
                        // (2) EventDayDetector, a price-based entry gate. If EOD flatten is ever disabled,
                        // overnight earnings risk is UNPROTECTED — say so loudly.
                        logger.warn("Earnings calendar UNCONFIGURED: no ALPHA_VANTAGE_API_KEY or EARNINGS_CALENDAR_FILE. "
                            + "Coverage is UNKNOWN; protection relies on EOD flatten + the price-based event-day gate.");
                        if (!config.isEodExitEnabled()) {
                            logger.error("🚨 EOD_EXIT_ENABLED=false AND earnings calendar inert — positions can be held through "
                                + "earnings with NO earnings protection. Re-enable EOD exit or configure a calendar key.");
                        }
                    }
                    riskGate.setEarningsCalendar(calendar);
                }
            }
        }
        riskGate.circuitBreakers().computeIfAbsent(brokerName, b -> new CircuitBreakerState(
            config.getCircuitBreakerConsecutiveLosses(),
            config.getCircuitBreakerSessionDrawdownPercent() / 100.0));

        // Cycle interval: MAIN reads MAIN_CYCLE_INTERVAL_MS, others read EXP_CYCLE_INTERVAL_MS
        // Defaults: MAIN=20s, EXPERIMENTAL=40s — reduces API calls vs old 10s for both
        String intervalEnvKey = profile.isMainProfile() ? "MAIN_CYCLE_INTERVAL_MS" : "EXP_CYCLE_INTERVAL_MS";
        long defaultMs = profile.isMainProfile() ? 20_000L : 40_000L;
        String envVal = System.getenv(intervalEnvKey);
        long intervalMs = defaultMs;
        if (envVal != null && !envVal.isBlank()) {
            try { intervalMs = Long.parseLong(envVal); } catch (NumberFormatException ignored) {}
        }
        this.sleepDuration = Duration.ofMillis(intervalMs);
        logger.info("[{}] Cycle interval: {}ms (env: {})", profile.name(), intervalMs, intervalEnvKey);
        
        logger.info("═══════════════════════════════════════════════════════");
        logger.info("[{}] Profile initialized with ${} capital, {} symbols",
            profile.name(), String.format("%.2f", capital), initialSymbols.size());
        logger.info("[{}] RiskManager peak equity set to: ${}", 
            profile.name(), String.format("%.2f", capital));
        logger.info("[{}] Synced {} positions from Alpaca",
            profile.name(), portfolio.getActivePositionCount());
        
        // Log last Claude end-of-session review suggestion so operator sees it on startup
        String claudeKey = System.getenv("CLAUDE_API_KEY");
        if (claudeKey != null && !claudeKey.isBlank()) {
            new com.trading.ai.ClaudeSessionReviewer(database, claudeKey).logLastReviewIfPresent();
        }

        // Restore today's realized P&L from DB so the daily loss circuit breaker
        // survives restarts. Without this, redeploying mid-day resets todayPnL to 0
        // and the bot can re-enter after hitting the daily loss limit.
        try {
            this.todayPnL = database.getTodayPnL();
            if (this.todayPnL != 0.0) {
                logger.info("[{}] Restored today's P&L from DB: ${}", profile.name(), String.format("%.2f", this.todayPnL));
            }
        } catch (Exception e) {
            logger.warn("[{}] Failed to restore todayPnL from DB: {}", profile.name(), e.getMessage());
        }

        // Log AI component status
        if (sentimentAnalyzer != null) logger.info("[{}] 🧠 AI: Sentiment Analysis ENABLED", profile.name());
        if (signalPredictor != null) logger.info("[{}] 🤖 AI: ML Prediction ENABLED", profile.name());
        if (anomalyDetector != null) logger.info("[{}] 🔍 AI: Anomaly Detection ENABLED", profile.name());
        if (riskPredictor != null) logger.info("[{}] ⚡ AI: Risk Prediction ENABLED", profile.name());
        
        logger.info("═══════════════════════════════════════════════════════");
    }
    
    @Override
    public void run() {
        logger.info("[{}] Profile thread started", profile.name());
        
        // Position sync already done in constructor - no need to sync again
        logger.info("[{}] Starting trading with {} active positions", 
            profile.name(), portfolio.getActivePositionCount());
        
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                runObservedCycleWithMutationScope(this::runTradingCycle);
                // Send heartbeat to safety system
                com.trading.bot.TradingBot.beat("Profile-" + profile.name());
                Thread.sleep(sleepDuration);
            } catch (InterruptedException e) {
                logger.info("[{}] Profile thread interrupted", profile.name());
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                logger.error("[{}] Error in trading cycle", profile.name(), e);
                try {
                    Thread.sleep(sleepDuration);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        
        logger.info("[{}] Profile thread stopped", profile.name());
    }
    
    @FunctionalInterface
    interface ObservedCycle {
        void run() throws Exception;
    }

    /**
     * The profile thread owns a synchronous logical cycle, not just HTTP calls.
     * Reconciliation, fill accounting, cooldowns, EOD commits and telemetry must
     * complete before this scope drains. The nested entry/exit/transport scopes
     * remain admitted on the same thread. No production freeze activation; these
     * scopes do not prove quiescence of other services or background DB writers.
     */
    void runObservedCycleWithMutationScope(ObservedCycle cycle) throws Exception {
        try (var scope = Objects.requireNonNull(client.beginMutationScope(), "Missing profile mutation scope")) {
            entryCycle = null;
            sessionBars = SessionBars.EMPTY;
            historyReads = 0;
            buys = sells = attempts = 0;
            reasons.clear();
            cycleOutcome = "SCANNED";
            coverUnknown = riskScanIncomplete = unverifiedSubmission = false;
            earlyRiskChecked = new HashSet<>();
            auditInventory = null;
            reconciledInventory = null;
            releaseCandidate = "NOT_TESTED";
            evaluatedSymbols = holdDecisions = missingBars = staleBars = symbolErrors = 0;
            boolean completed = false;
            try {
                cycle.run();
                describeHeldStop();
                completed = true;
            } finally {
                entryCycle = null;
                sessionBars = SessionBars.EMPTY;
                recordCycle(completed);
                String result = coverUnknown || riskScanIncomplete || unverifiedSubmission ? "BLOCKED"
                        : evaluatedSymbols > 0 && "SCANNED".equals(cycleOutcome) ? "EVALUATING" : releaseCandidate;
                lastEntryCheck = new EntryCheck(Instant.now(), completed ? result : "BLOCKED");
            }
        }
    }

    /** The health probe reads the last completed cycle without contacting the broker. */
    public String releaseEntryState() {
        var checked = lastEntryCheck;
        if (checked == null || checked.at().isBefore(Instant.now().minusSeconds(75))
                || com.trading.bot.TradingBot.isEmergencyTriggered()
                || com.trading.bot.TradingBot.isHeartbeatPaused()
                || isPortfolioStopLossHaltActive() || isMaxDrawdownHaltActive()) return "BLOCKED";
        if ("OPEN_READY".equals(checked.state()) || "PREOPEN_ARMED".equals(checked.state())) {
            var breaker = riskGate.circuitBreakers().get(brokerName);
            if (breaker == null || breaker.shouldHaltEntries()) return "BLOCKED";
        }
        return checked.state();
    }

    private boolean deployPaused() {
        return com.trading.bot.DeploymentMaintenance.isActive();
    }

    private boolean accountCanEnter(JsonNode account) {
        return isCanonicalBuyIdentity(account.path("id").textValue()) && finalFundsAvailable(account)
                && accountAmount(account, "buying_power") > 0
                && "ACTIVE".equals(account.path("status").asText())
                && account.path("trading_blocked").isBoolean() && !account.path("trading_blocked").booleanValue()
                && account.path("account_blocked").isBoolean() && !account.path("account_blocked").booleanValue();
    }

    // Run before the closed-market return. Cannot scan symbols or send orders.
    private void prepareClosedSession(boolean beforeOpen, boolean reconciled, String prefix) {
        if (!reconciled || !config.isCircuitBreakerEnabled() || !"alpaca".equalsIgnoreCase(brokerName)) return;
        var breaker = riskGate.circuitBreakers().get(brokerName);
        if (breaker == null || (!beforeOpen && !deployPaused())) return;
        try {
            var funds = readCycleFunds(client::getAccount, () -> {});
            var account = funds.account();
            String id = account.path("id").textValue();
            if (!isCanonicalBuyIdentity(id)) return;
            if (beforeOpen) {
                breaker.observeLiveSession(database, id, funds.equity(), true);
                if (breaker.shouldHaltEntries()) {
                    cycleOutcome = "PREOPEN_RISK_BLOCKED";
                    return;
                }
            } else if (!breaker.reserveForNextSession(database, id)) return;
            if (deployPaused() && accountCanEnter(account) && !exitEvaluator.urgentIncidentBlocksEntries(prefix)
                    && !database.hasUnresolvedBrokerIntents(brokerName)
                    && !portfolioRiskManager.shouldHaltTrading(funds.equity())
                    && !riskManager.shouldHaltTrading(funds.equity())) {
                releaseCandidate = beforeOpen ? "PREOPEN_ARMED" : "NEXT_SESSION_PENDING";
            }
        } catch (RuntimeException unavailable) {
            cycleOutcome = "SESSION_PREPARATION_FAILED";
            logger.warn("Session risk preparation unavailable, will retry");
        }
    }

    private void recoverIdleDeployment(CircuitBreakerState breaker, CycleFunds funds,
                                       boolean reconciled, String prefix) {
        if (!reconciled || !breaker.needsIdleProof() || !deployPaused()
                || !(client.getDelegate() instanceof com.trading.api.AlpacaClient alpaca)) return;
        try {
            var start = Instant.now();
            var day = start.atZone(EOD_ET).toLocalDate();
            if (accountCanEnter(funds.account()) && !database.hasUnresolvedBrokerIntents(brokerName)
                    && !exitEvaluator.urgentIncidentBlocksEntries(prefix) && portfolio.getActivePositionCount() == 0
                    && isGoodEntryTime() && alpaca.verifiedIdleDay(day, funds.account())
                    && Instant.now().isBefore(start.plusSeconds(30)) && deployPaused() && isGoodEntryTime()) {
                breaker.bindVerifiedIdleSession(database, funds.account().path("id").textValue(), day, funds.equity());
            }
        } catch (Exception unknown) {
            logger.warn("Cannot verify idle deployment, retaining session risk hold");
        }
    }

    private void runTradingCycle() throws Exception {
        String profilePrefix = "[" + profile.name() + "]";

        // Clean up expired stop-loss cooldowns to prevent memory leak
        cleanupExpiredCooldowns();

        // Reconcile internal portfolio state with Alpaca positions
        boolean reconciliationReady = reconcilePortfolioWithBroker(profilePrefix);

        try {
            exitEvaluator.reportOutstandingUrgentExits(profilePrefix);
        } catch (RuntimeException e) {
            logger.error("{} Cannot recover urgent exit incidents; verify broker protection", profilePrefix, e);
        }

        // Give scheduled liquidation first ownership of the exit path. It must be reachable
        // even if account equity, regime, market bars or other analysis is unavailable.
        if (processScheduledEod(profilePrefix, reconciliationReady)) return;

        // Retry any protective exits that failed in a previous cycle (e.g., API down).
        // Only drain during market hours — pre-market market orders get rejected by Alpaca
        // (extended_hours=false), which throws an exception and keeps the symbol in the queue,
        // causing a cancel-and-replace loop every 20s from market close until open.
        if (!riskGate.urgentExitQueue().isEmpty()) {
            if (guardedRegularMarketOpen()) {
                if (client.hasDurableSellSafety()) {
                    var cutoff = verifiedUrgentClose();
                    if (cutoff != null) exitEvaluator.drainUrgentExitQueue(profilePrefix, cutoff);
                } else {
                    exitEvaluator.drainUrgentExitQueue(profilePrefix);
                }
            } else {
                logger.debug("{} Urgent exit queue has {} symbol(s) — holding until market open",
                    profilePrefix, riskGate.urgentExitQueue().size());
            }
        }

        checkLocalProtection(profilePrefix, this::guardedRegularMarketOpen);

        // Get current market regime (uses advanced detection if enabled)
        MarketRegime regime;
        List<String> targetSymbols;
        double currentVix;
        boolean measuredVix;
        
        boolean detectRegime = config.isRegimeDetectionEnabled();
        var initial = detectRegime ? regimeDetector.getCurrentRegime() : null;
        // Get account equity (cash + position values) for accurate P&L calculation
        var funds = readCycleFunds(client::getAccount, () -> {
            this.latestEquity = 0.0; // Existing exit logic uses its unavailable-equity fallback.
            checkExistingPositionExits(profilePrefix);
        });

        com.trading.analysis.MarketRegimeDetector.MarketRegimeAnalysis lastRegimeAnalysis = null;
        if (detectRegime) {
            // Do not spend additional recovery time ahead of held-position exits.
            var regimeAnalysis = initial;
            if (initial != null && initial.volatilitySource() == MarketRegimeDetector.VolatilitySource.UNAVAILABLE
                    && portfolio.getActivePositionCount() == 0 && reconciliationReady) {
                var refreshed = regimeDetector.beforeSelection(initial);
                if (refreshed != null) regimeAnalysis = refreshed;
            }
            var detail = regimeDetector.volatilityDetail(regimeAnalysis);
            if (detail != null) observed(detail);
            lastRegimeAnalysis = regimeAnalysis;
            var decision = EntryRegimePolicy.resolve(regimeAnalysis, config.getMinRegimeConfidence());
            entryRegimeUnknown = !decision.known();
            regime = decision.regime();
            currentVix = regimeAnalysis.vix();
            scanSource = regimeAnalysis.volatilitySource();
            measuredVix = scanSource == MarketRegimeDetector.VolatilitySource.VIX;

            targetSymbols = symbolSelector.selectSymbols(regime);
            logger.debug("{} {}", profilePrefix, regimeAnalysis.getSummary());

            // Feed real advance/decline breadth from the regime detector into the breadth analyzer.
            // Previously MarketBreadthAnalyzer used random simulation (50-80%) — now it reflects
            // actual 5-day sector breadth (SPY/QQQ/IWM/DIA/XLK/XLF/XLE/XLV) so the Phase 3
            // breadth filter is meaningful rather than always passing.
            marketBreadthAnalyzer.updateBreadth(regimeAnalysis.breadth().strength());
        } else {
            // Fallback to simple VIX-based selection
            var reading = volatilityFilter.currentObservation();
            var decision = EntryRegimePolicy.simple(reading);
            scanSource = reading.source();
            measuredVix = reading.hasIndex();
            currentVix = measuredVix ? reading.vix() : 20.0;
            entryRegimeUnknown = !decision.known();
            regime = decision.regime();
            targetSymbols = symbolSelector.selectSymbols(regime);
        }
        
        boolean bearish = regime == MarketRegime.WEAK_BEAR || regime == MarketRegime.STRONG_BEAR;
        bearishRegimeMarketStart = bearishStart(bearishRegimeMarketStart, Instant.now(), regime,
                !entryRegimeUnknown, bearish && marketHoursFilter.isMarketOpen());
        if (!entryRegimeUnknown && lastRegimeAnalysis != null && lastRegimeAnalysis.regime() != null)
            observed("RAW_" + lastRegimeAnalysis.regime().name());

        // This check precedes symbol analysis. It is not a rejected BUY.
        if (scanSource != null) observed("SOURCE_" + scanSource.name());
        if (!entryRegimeUnknown && regime != null) observed("MODE_" + regime.name());
        if (entryRegimeUnknown) observed(lastRegimeAnalysis == null
                ? "REGIME_NO_VOLATILITY" : lastRegimeAnalysis.missingInputCode());
        else if (regime == MarketRegime.HIGH_VOLATILITY) observed("REGIME_SCAN_EXIT_ONLY");

        var account = funds.account();
        sessionRiskAccountId = account.path("id").textValue();
        var accountEquity = funds.equity();
        var buyingPower = funds.buyingPower();
        if (config.isCircuitBreakerEnabled() && "alpaca".equalsIgnoreCase(brokerName)) {
            var breaker = riskGate.circuitBreakers().get(brokerName);
            if (breaker != null) {
                try {
                    breaker.observeLiveSession(database, sessionRiskAccountId, accountEquity, reconciliationReady);
                    recoverIdleDeployment(breaker, funds, reconciliationReady, profilePrefix);
                } catch (RuntimeException failure) {
                    logger.error("{} Session risk recovery failed; entries blocked for the session", profilePrefix, failure);
                }
            }
        }

        // Sync PDT day trade count from Alpaca server to prevent local DB divergence.
        // Only do this for Alpaca — other brokers don't report daytrade_count and must
        // not overwrite Alpaca's authoritative count with their own (possibly 0) value.
        if ("alpaca".equalsIgnoreCase(brokerName) && account.has("daytrade_count")) {
            pdtProtection.syncWithAlpaca(account.get("daytrade_count").asInt(0));
        }
        
        // Use actual account equity for ALL decisions — adapts dynamically as capital grows.
        // The old Math.min(accountEquity, capital) cap prevented the bot from using extra
        // capital deposited after startup. Now the full real balance is used every cycle.
        var equity = accountEquity;

        // Store latest market state for use in profit target checks
        this.latestVix = currentVix;
        if (!entryRegimeUnknown && regime != this.latestRegime) {
            logger.info("[REGIME_CHANGE] {} {}→{} vix={}", profile.name(),
                this.latestRegime != null ? this.latestRegime.name() : "INIT", regime.name(),
                String.format("%.1f", currentVix));
            var ra = lastRegimeAnalysis;
            database.saveRegimeLog(
                regime.name(),
                ra != null ? ra.confidence() : 1.0,
                ra != null ? ra.breadth().strength() : 0.0,
                ra != null ? ra.trend().direction().name() : "UNKNOWN",
                ra != null ? ra.volume().trend().name() : "UNKNOWN");
        }
        this.latestRegime = regime;
        this.latestEquity = equity;

        // Persist regime streak — used by position sizing to reduce exposure after
        // 3+ consecutive bearish days (WEAK_BEAR or STRONG_BEAR).
        if (!entryRegimeUnknown && regime != null) {
            database.updateRegimePersistence(regime.name());
        }

        // Update static snapshots for dashboard visibility
        riskGate.setLatestVixSnapshot(measuredVix ? currentVix : 0.0);
        riskGate.setLatestRegimeSnapshot(!entryRegimeUnknown && regime != null ? regime.name() : "UNKNOWN");
        riskGate.setLatestTargetSymbolsSnapshot(String.join(",", targetSymbols));
        
        logger.debug("{} Account equity: ${}, Buying power: ${}, Using: ${}", 
            profilePrefix, 
            String.format("%.2f", accountEquity),
            String.format("%.2f", buyingPower), 
            String.format("%.2f", equity));
        
        checkExistingPositionExits(profilePrefix, Double.isFinite(currentVix) && currentVix > 0);

        if (exitEvaluator.urgentIncidentBlocksEntries(profilePrefix)) {
            logger.error("{} Unresolved urgent exit: reconcile broker position, orders and execution before new entries", profilePrefix);
            cycleOutcome = "URGENT_EXIT";
            observed(exitEvaluator.urgentIncidentReason());
            return;
        }

        if (!reconciliationReady) {
            cycleOutcome = "RECONCILIATION";
            return;
        }

        // ========== EMERGENCY / PAUSE GUARD ==========
        // Risk exits above already ran. Skip all new entries if emergency or paused.
        if (com.trading.bot.TradingBot.isEmergencyTriggered()) {
            logger.warn("{} EMERGENCY ACTIVE — skipping new entries this cycle", profilePrefix);
            cycleOutcome = "EMERGENCY";
            return;
        }
        if (com.trading.bot.TradingBot.isTradingPaused()) {
            // Exercise the downstream gates under maintenance without permitting a BUY.
            if (deployPaused() && !entryRegimeUnknown && regime != MarketRegime.HIGH_VOLATILITY
                    && config.isCircuitBreakerEnabled() && !targetSymbols.isEmpty()
                    && accountCanEnter(account) && !com.trading.bot.TradingBot.isHeartbeatPaused()
                    && riskGate.circuitBreakers().get(brokerName) != null && !isAnyCircuitBreakerTripped()
                    && !portfolioRiskManager.shouldHaltTrading(equity) && !riskManager.shouldHaltTrading(equity)
                    && guardedRegularMarketOpen() && isGoodEntryTime()
                    && targetSymbols.stream().filter(symbol -> !config.getSymbolBlacklist().contains(symbol.toUpperCase(Locale.ROOT)))
                        .limit(5).anyMatch(symbol -> client.getLatestBar(symbol).filter(LiveBarQuality::usable).isPresent())) {
                releaseCandidate = "OPEN_READY";
            }
            logger.info("{} TRADING PAUSED — skipping new entries this cycle", profilePrefix);
            cycleOutcome = "PAUSED";
            return;
        }
        if (com.trading.bot.TradingBot.isHeartbeatPaused()) {
            logger.info("{} HEARTBEAT SOFT-PAUSE — skipping new entries this cycle (exits still run normally)", profilePrefix);
            cycleOutcome = "HEARTBEAT";
            return;
        }

        // ========== EQUITY-CURVE CIRCUIT BREAKER (Tier 3.10) ==========
        // Per-broker session breaker: trips on N consecutive losses or session drawdown.
        // Auto-resets at NY day rollover. Skips new entries until the next session.
        if (config.isCircuitBreakerEnabled()) {
            CircuitBreakerState cb = riskGate.circuitBreakers().get(brokerName);
            if (cb == null) {
                logger.error("{} Circuit breaker unavailable; skipping entries", profilePrefix);
                cycleOutcome = "BREAKER_UNKNOWN";
                return;
            } else {
                if (!"alpaca".equalsIgnoreCase(brokerName)) cb.rolloverIfNewDay(accountEquity);
                if (cb.shouldHaltEntries()) {
                    logger.warn("{} 🚨 CIRCUIT BREAKER {} — halting new entries (consec losses={}, dd={}%)",
                        profilePrefix, cb.tripReason(), cb.getConsecutiveLosses(),
                        String.format("%.2f", cb.getSessionDrawdownPct() * 100.0));
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] 🚨 CIRCUIT BREAKER %s — entries halted (%s)",
                            profile.name(), cb.tripReason(),
                            cb.tripReason() == CircuitBreakerState.TripReason.EQUITY_UNAVAILABLE
                                ? "waiting for valid account equity" : "resets next session"),
                        "ERROR");
                    if (!lastCircuitBreakerTripped) {
                        com.trading.bot.TradingBot.logSystemEvent("circuit_breaker_tripped",
                            String.format("%s (consec losses=%d, dd=%.2f%%)", cb.tripReason(),
                                cb.getConsecutiveLosses(), cb.getSessionDrawdownPct() * 100.0));
                        lastCircuitBreakerTripped = true;
                    }
                    cycleOutcome = "BREAKER_TRIPPED";
                    return;
                } else if (lastCircuitBreakerTripped) {
                    com.trading.bot.TradingBot.logSystemEvent("circuit_breaker_reset", "risk controls cleared, entries resumed");
                    lastCircuitBreakerTripped = false;
                }
            }
        }

        // ========== PORTFOLIO-LEVEL STOP LOSS CHECK ==========
        // Halts NEW entries only — protective exits above have already run
        if (portfolioRiskManager.shouldHaltTrading(accountEquity)) {
            riskGate.setPortfolioStopLossHaltActive(true);
            logger.error("{} 🛑 PORTFOLIO STOP LOSS - Halting new entries (protective exits already checked)", profilePrefix);

            // Risk telemetry errors cannot undo an already triggered loss halt.
            String riskSummary;
            try {
                riskSummary = portfolioRiskManager.assessRisk(client.getDelegate(), accountEquity).getSummary();
            } catch (Exception riskError) {
                riskSummary = "BROKER PORTFOLIO RISK UNKNOWN — loss halt remains active";
                logger.error("{} {}", profilePrefix, riskSummary, riskError);
            }
            logger.error("{} {}", profilePrefix, riskSummary);

            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] PORTFOLIO STOP LOSS HIT - New entries halted", profile.name()),
                "ERROR"
            );
            if (!lastPortfolioStopLossHalted) {
                com.trading.bot.TradingBot.logSystemEvent("portfolio_stop_loss_halted", riskSummary);
                lastPortfolioStopLossHalted = true;
            }

            cycleOutcome = "PORTFOLIO_STOP";
            return; // Skip new entries only
        } else {
            riskGate.setPortfolioStopLossHaltActive(false);
            if (lastPortfolioStopLossHalted) {
                com.trading.bot.TradingBot.logSystemEvent("portfolio_stop_loss_cleared", "equity recovered above the halt threshold");
                lastPortfolioStopLossHalted = false;
            }
        }

        // ========== CLEANUP EXCESS POSITIONS ==========
        // Auto-close worst positions if over limit
        // Only during market hours — sell orders can't fill pre-market
        if (guardedRegularMarketOpen()) {
            exitEvaluator.cleanupExcessPositions(profilePrefix,
                    client.hasDurableSellSafety() && portfolio.getActivePositionCount() > config.getMaxPositionsAtOnce()
                            ? verifiedUrgentClose() : null);
        }

        // Check market hours
        boolean isMarketOpen = guardedRegularMarketOpen();
        boolean bypassMarketHours = config.isMarketHoursBypassEnabled();

        if (!isMarketOpen && !bypassMarketHours) {
            logger.debug("{} Market is closed", profilePrefix);
            cycleOutcome = "MARKET_CLOSED";
            return;
        }

        // Check entry timing (avoid first 15 minutes)
        if (!isGoodEntryTime()) {
            logger.debug("{} Not in entry window - skipping new entries", profilePrefix);
            cycleOutcome = "ENTRY_WINDOW";
            return;
        }

        // Check for max drawdown
        if (riskManager.shouldHaltTrading(equity)) {
            riskGate.setMaxDrawdownHaltActive(true);
            logger.error("{} HALTING TRADING: Max drawdown exceeded!", profilePrefix);
            cycleOutcome = "DRAWDOWN";
            return;
        } else {
            riskGate.setMaxDrawdownHaltActive(false);
        }

        // As in replay, wait for a known regime BEFORE running entry strategies.
        // Exit and reconciliation work never depends on availability of a new bar.
        entryCycle = DecisionCycle.at(Instant.now(), new EntryRegimePolicy.Decision(regime, !entryRegimeUnknown));
        observed("PHASE_" + entryCycle.phase().name());

        // Run held-symbol strategy exits before consuming funds or rejecting other
        // candidates on a holding that may be closed later in this same scan.
        var activeSymbols = portfolio.getActiveStoredSymbols();
        Set<String> symbolsToProcess = exitFirstOrder(entryCycle.ready() ? targetSymbols : List.of(), activeSymbols);
        engineSnapshot = null;
        sessionBars = SessionBars.EMPTY;
        if (entryCycle.ready() && testSimulator == null && client != null
                && client.getDelegate() instanceof com.trading.api.AlpacaClient) {
            sessionBars = SessionBars.read(targetSymbols,activeSymbols,entryCycle.through(),client::scanBars);
            for (int i=0; i<sessionBars.failedReads(); i++) observed("SCAN_BATCH_FAILED");
            for (String ignored : sessionBars.repaired()) observed("SCAN_FIVE_REPAIRED");
        }
        if (entryCycle.ready() && testSimulator == null && engineUniverse != null
                && Math.floorMod(entryCycle.through().getEpochSecond(),300) < 120) {
            try {
                engineSnapshot = engineUniverse.scan(entryCycle,targetSymbols,activeSymbols,
                        config.getInverseEtfSymbols(),regime,s -> {
                            var series = sessionBars.five().get(s);
                            return series == null || series.isEmpty() ? client.getBars(s,"5Min",82) : series;
                        });
                symbolsToProcess = engineSnapshot.order(symbolsToProcess,activeSymbols);
                logger.debug("{} E2 market={} covered={} missing={}",profilePrefix,engineSnapshot.market(),
                        engineSnapshot.picks().size(),engineSnapshot.missing());
            } catch (RuntimeException missing) {
                logger.warn("{} Intraday ranking unavailable, preserving existing order",profilePrefix);
            }
        }
        if (testSimulator == null && entryCycle.ready()) {
            var now = Instant.now();
            var prices = new HashMap<>(sessionBars.prices(entryCycle.through(),now));
            if (sessionBars == SessionBars.EMPTY && rankingBars != null) {
                rankingBars.entrySet().removeIf(e -> LiveBarQuality.assess(e.getValue(), now) != LiveBarQuality.FRESH);
                prices.putAll(rankingBars);
            }
            if (fractionalAt != null) fractionalAt.values().removeIf(t -> t.isBefore(now.minusSeconds(60)));
            try {
                double ceiling = scanCeiling(account, equity, buyingPower);
                for (String symbol : symbolsToProcess) {
                    if (activeSymbols.contains(symbol)) continue;
                    var candidate = prices.get(symbol);
                    if (candidate == null || !Double.isFinite(ceiling) || ceiling < 0)
                        observed("SCAN_PRICE_UNKNOWN");
                    else if (candidate.close() > ceiling) observed("SCAN_ABOVE_CEILING");
                    else observed("SCAN_WHOLE_POSSIBLE");
                }
                symbolsToProcess = wholeShareOrder(symbolsToProcess, activeSymbols, prices,
                        fractionalAt == null ? Map.of() : fractionalAt, ceiling, now,
                        engineSnapshot,regime,config.getEngineFrictionBps());
            } catch (RuntimeException unavailable) {
                logger.debug("Scan priority unavailable, using original exit-first order");
            }
        }

        logger.debug("{} Processing {} symbols", profilePrefix, symbolsToProcess.size());
        
        // Trade each symbol
        for (String symbol : symbolsToProcess) {
            try {
                if (earlyRiskChecked != null && earlyRiskChecked.contains(symbol)) continue;
                tradeSymbol(symbol, targetSymbols, equity, buyingPower, regime, currentVix, profilePrefix);
            } catch (PDTRejectedException e) {
                symbolErrors++;
                riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + exitEvaluator.millisUntilMarketClose());
                logger.warn("{} PDT rejected for {} — blocking sell attempts until market close", profilePrefix, symbol);
            } catch (Exception e) {
                symbolErrors++;
                logger.error("{} Error processing {}", profilePrefix, symbol, e);
                
                // ========== AUTONOMOUS ERROR DETECTION & HEALING ==========
                if (errorDetector != null && configSelfHealer != null) {
                    try {
                        // Analyze error
                        var analysis = errorDetector.analyze(e, "Trading " + symbol);
                        
                        // Trigger self-healing if needed
                        if (analysis.shouldHeal()) {
                            logger.warn("🔧 Triggering self-heal for: {}", analysis.getSummary());
                            configSelfHealer.heal(analysis).thenAccept(result -> {
                                if (result.success()) {
                                    logger.info("✅ Self-heal completed: {}", result.message());
                                } else {
                                    logger.warn("⚠️ Self-heal failed: {}", result.message());
                                }
                            });
                        }
                    } catch (Exception healError) {
                        logger.error("❌ Error during self-healing", healError);
                    }
                }
            }
        }
        
        // Scalp-priority scan: always evaluate high-liquidity symbols for scalp every cycle,
        // even when not in the current main batch rotation.
        if (entryCycle.ready() && config.isScalpStrategyEnabled()) {
            runScalpPriorityScan(symbolsToProcess, equity, buyingPower, regime, currentVix, profilePrefix);
        }

        // Log portfolio status
        logger.info("{} Portfolio: {} active positions",
            profilePrefix, portfolio.getActivePositionCount());

        // Evaluate and adjust parameters autonomously
        adaptiveManager.evaluateAndAdjust();
        
        // Analyze correlation of OPEN positions only (not full watchlist)
        if (portfolio.getActivePositionCount() >= 2) {
            try {
                var openSymbols = new java.util.ArrayList<>(portfolio.getActiveStoredSymbols());
                var correlation = correlationCalculator.analyzePortfolio(openSymbols);
                if (!correlation.highCorrelations().isEmpty()) {
                    logger.debug("{} Open position correlation: diversification={}", profilePrefix,
                        String.format("%.2f", correlation.diversificationScore()));
                }
            } catch (Exception e) {
                logger.debug("{} Could not analyze correlation: {}", profilePrefix, e.getMessage());
            }
        }
        
        // Check portfolio rebalancing needs
        try {
            var positions = client.getPositions();
            Map<String, Double> currentPositions = new HashMap<>();
            for (var pos : positions) {
                currentPositions.put(pos.symbol(), pos.marketValue());
            }
            
            var rebalanceRec = portfolioRebalancer.checkRebalanceNeeded(currentPositions, equity);
            
            if (rebalanceRec.shouldRebalance()) {
                logger.info("{} 🔄 {}", profilePrefix, rebalanceRec.reason());
                // Note: Actual rebalancing execution would go here
                // For now, just log the recommendation
            }
        } catch (Exception e) {
            logger.debug("{} Could not check rebalancing: {}", profilePrefix, e.getMessage());
        }
        
        // Broadcast updates for dashboard widgets
        broadcastProfileUpdate(equity);
        // Broadcast account data (equity, buying power, profit targets from config)
        broadcastAccountData(equity);
        // Broadcast system status and market analysis for dashboard
        broadcastDashboard(isMarketOpen, measuredVix ? currentVix : 0.0);
        
        // Broadcast Real-Time Focus Dashboard data
        broadcastBotStatusData(isMarketOpen, measuredVix ? currentVix : 0.0);
        broadcastProfitTargetsData();
    }
    
    // Resolve a broker calendar row, preserving the configured lead time on early closes.
    // Do not treat malformed data or an invalid configuration as a holiday.
    static Optional<EodSession> parseEodSession(java.time.LocalDate date, JsonNode rows, String configuredExitTime) {
        if (rows == null || !rows.isArray()) throw new IllegalArgumentException("Invalid market calendar");
        if (rows.isEmpty()) return Optional.empty();
        if (rows.size() != 1 || !date.toString().equals(rows.get(0).path("date").asText())) {
            throw new IllegalArgumentException("Unexpected market calendar date");
        }
        var row = rows.get(0);
        var configured = java.time.LocalTime.parse(configuredExitTime);
        if (configured.isBefore(REGULAR_OPEN) || !configured.isBefore(REGULAR_CLOSE)) {
            throw new IllegalArgumentException("EOD exit must be before regular close");
        }
        var open = date.atTime(java.time.LocalTime.parse(row.path("open").asText())).atZone(EOD_ET).toInstant();
        var close = date.atTime(java.time.LocalTime.parse(row.path("close").asText())).atZone(EOD_ET).toInstant();
        if (!close.isAfter(open)) throw new IllegalArgumentException("Invalid regular session interval");
        var deadline = close.minus(Duration.between(configured, REGULAR_CLOSE));
        if (deadline.isBefore(open)) deadline = open;
        return Optional.of(new EodSession(open, close, deadline));
    }

    private Optional<EodSession> calendarForEod(Instant now) {
        var date = now.atZone(EOD_ET).toLocalDate();
        if (date.equals(eodCalendarDate)
                && (eodCalendar != null || (nextEodCalendarAttempt != null && now.isBefore(nextEodCalendarAttempt)))) {
            return eodCalendar;
        }
        eodCalendarDate = date;
        eodCalendar = null;
        nextEodCalendarAttempt = now.plus(Duration.ofMinutes(1));
        try {
            eodCalendar = parseEodSession(date, client.getDelegate().getMarketCalendar(date), config.getEodExitTime());
        } catch (Exception unavailable) {
            logger.warn("EOD_CALENDAR_UNKNOWN: regular session or exit deadline unavailable ({})",
                    unavailable.getClass().getSimpleName());
        }
        return eodCalendar;
    }

    // Broker clock must confirm the same regular session and be fresh. Unknown never
    // authorizes a new order. This also prevents a local clock/configuration error
    // from sending EOD orders during premarket, after-hours or an unexpected closure.
    static boolean eodClockConfirmsOpen(JsonNode clock, Instant now, Instant expectedClose) {
        try {
            if (clock == null || !clock.path("is_open").isBoolean() || !clock.path("is_open").booleanValue()) return false;
            var brokerNow = java.time.OffsetDateTime.parse(clock.path("timestamp").asText()).toInstant();
            var close = java.time.OffsetDateTime.parse(clock.path("next_close").asText()).toInstant();
            return Duration.between(brokerNow, now).abs().compareTo(Duration.ofSeconds(30)) <= 0
                    && brokerNow.isBefore(close) && now.isBefore(close)
                    && (expectedClose == null || expectedClose.equals(close));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private boolean brokerConfirmsEodMarketOpen(Instant expectedClose) {
        var now = Instant.now();
        // Reuse only a recent confirmed sample within a cycle; never let it
        // authorize an action at/after the reported regular-session close.
        if (eodClockValidUntil != null && now.isBefore(eodClockValidUntil)) {
            return eodClockClose != null && now.isBefore(eodClockClose)
                    && (expectedClose == null || expectedClose.equals(eodClockClose));
        }
        eodClockClose = null;
        eodClockValidUntil = now.plusSeconds(10); // throttle unavailable clock retries
        try {
            var clock = client.getDelegate().getClock();
            now = Instant.now();
            if (!eodClockConfirmsOpen(clock, now, expectedClose)) return false;
            eodClockClose = java.time.OffsetDateTime.parse(clock.path("next_close").asText()).toInstant();
            var brokerNow = java.time.OffsetDateTime.parse(clock.path("timestamp").asText()).toInstant();
            // Bound sample age, and avoid per-symbol requests during a normal scan.
            eodClockValidUntil = now.plusSeconds(20);
            if (brokerNow.plusSeconds(30).isBefore(eodClockValidUntil)) {
                eodClockValidUntil = brokerNow.plusSeconds(30);
            }
            return true;
        } catch (Exception unavailable) {
            return false;
        }
    }

    private boolean guardedRegularMarketOpen() {
        if (!marketHoursFilter.isMarketOpen()) return false;
        if (!config.isEodExitEnabled() || client == null || !client.hasDurableSellSafety()) return true;
        var now = Instant.now();
        var calendar = calendarForEod(now);
        if (calendar == null) return brokerConfirmsEodMarketOpen(null);
        if (calendar.isEmpty()) return false;
        var session = calendar.get();
        now = Instant.now();
        return !now.isBefore(session.open()) && now.isBefore(session.close())
                && brokerConfirmsEodMarketOpen(session.close());
    }

    /** Urgent protective exits use the broker's freshly verified regular-session
     * close; if a calendar is available, it must agree. Unknown/expired clocks
     * do not authorize new requests. Clock-only fallback is for risk, not entries.
     */
    private Instant verifiedUrgentClose() {
        var calendar = calendarForEod(Instant.now());
        if (calendar != null && calendar.isEmpty()) return null;
        var expectedClose = calendar == null ? null : calendar.get().close();
        if (!brokerConfirmsEodMarketOpen(expectedClose)) return null;
        var verifiedClose = eodClockClose;
        return verifiedClose != null && Instant.now().isBefore(verifiedClose) ? verifiedClose : null;
    }

    enum EodPhase { BEFORE_OPEN, BEFORE_DEADLINE, LIQUIDATE, AFTER_CLOSE }

    static EodPhase eodPhase(EodSession session, Instant now) {
        if (now.isBefore(session.open())) return EodPhase.BEFORE_OPEN;
        if (!now.isBefore(session.close())) return EodPhase.AFTER_CLOSE;
        if (now.isBefore(session.deadline())) return EodPhase.BEFORE_DEADLINE;
        return EodPhase.LIQUIDATE;
    }

    static EodPhase prepareSessionPhase(EodSession session, Instant now, boolean deployment, Runnable arm) {
        var phase = eodPhase(session, now);
        if (phase == EodPhase.BEFORE_OPEN && (deployment || !now.isBefore(session.open().minus(Duration.ofMinutes(30))))) {
            arm.run();
        }
        return phase;
    }

    private boolean processScheduledEod(String profilePrefix, boolean reconciliationReady) {
        if (!config.isEodExitEnabled() || !profile.isMainProfile()) return false;
        if (!client.hasDurableSellSafety()) {
            // Historical/mock compatibility. Live Alpaca always enables durable SELL safety.
            if (marketHoursFilter.isMarketOpen()) exitEvaluator.checkAndExecuteEodExit(profilePrefix);
            return false;
        }
        var now = Instant.now();
        var date = now.atZone(EOD_ET).toLocalDate();
        var calendar = calendarForEod(now);
        if (calendar == null) {
            // Calendar failure must not introduce fresh exposure. Existing protective
            // exits remain reachable only if the actual market clock confirms open.
            cycleOutcome = "EOD_CALENDAR_UNKNOWN";
            if (brokerConfirmsEodMarketOpen(null)) {
                if (client.hasDurableSellSafety()) {
                    var cutoff = verifiedUrgentClose();
                    if (cutoff != null) exitEvaluator.drainUrgentExitQueue(profilePrefix, cutoff);
                } else {
                    exitEvaluator.drainUrgentExitQueue(profilePrefix);
                }
                checkExistingPositionExits(profilePrefix);
            }
            return true;
        }
        if (calendar.isEmpty()) {
            cycleOutcome = "MARKET_CLOSED";
            prepareClosedSession(false, reconciliationReady, profilePrefix);
            return true;
        }
        var session = calendar.get();
        // Use a fresh instant after a potentially slow calendar call.
        now = Instant.now();
        switch (prepareSessionPhase(session, now, deployPaused(), () -> {
            cycleOutcome = "MARKET_CLOSED";
            prepareClosedSession(true, reconciliationReady, profilePrefix);
        })) {
            case BEFORE_OPEN -> {
                if ("SCANNED".equals(cycleOutcome)) cycleOutcome = "MARKET_CLOSED";
                return true;
            }
            case AFTER_CLOSE -> {
                cycleOutcome = observeEodAfterClose(profilePrefix, date, now, reconciliationReady);
                if ("EOD_BROKER_FLAT".equals(cycleOutcome)) prepareClosedSession(false, reconciliationReady, profilePrefix);
                return true; // Never attempt a new EOD/ordinary exit outside the regular session.
            }
            case BEFORE_DEADLINE -> {
                if (brokerConfirmsEodMarketOpen(session.close())) return false;
                cycleOutcome = "MARKET_CLOCK_UNKNOWN_OR_CLOSED";
                return true;
            }
            case LIQUIDATE -> { /* continue to confirmed regular-session liquidation */ }
        }

        if (!brokerConfirmsEodMarketOpen(session.close())) {
            cycleOutcome = "EOD_CLOCK_UNKNOWN_OR_CLOSED";
            return true;
        }
        cycleOutcome = exitEvaluator.checkAndExecuteEodExit(profilePrefix, date, session.close());
        // While flattening, there must be no second independent exit path or new entries.
        // A failed attempt is retried next cycle, after fresh broker reconciliation.
        return true;
    }

    private String observeEodAfterClose(String profilePrefix, java.time.LocalDate date, Instant now,
                                        boolean reconciliationReady) {
        if (date.equals(eodPostCloseDate) && nextEodPostCloseCheck != null
                && now.isBefore(nextEodPostCloseCheck)) return eodPostCloseOutcome;
        String outcome;
        try {
            var positions = client.getPositions();
            var orders = client.getOpenOrders(null);
            if (positions == null || orders == null || !orders.isArray()) outcome = "EOD_CLOSE_UNKNOWN";
            else if (!positions.isEmpty() || !orders.isEmpty()) outcome = "EOD_MISSED_CLOSE";
            else if (!reconciliationReady || exitEvaluator.urgentIncidentBlocksEntries(profilePrefix)
                    || !database.openReconciliationLots(brokerName).isEmpty()
                    || database.hasUnresolvedBrokerIntents(brokerName)) outcome = "EOD_FLAT_RECONCILIATION_UNKNOWN";
            else outcome = "EOD_BROKER_FLAT";
        } catch (RuntimeException unavailable) {
            outcome = "EOD_CLOSE_UNKNOWN";
        }
        if (!date.equals(eodPostCloseDate) || !outcome.equals(eodPostCloseOutcome)) {
            if ("EOD_BROKER_FLAT".equals(outcome)) logger.info("{} {}", profilePrefix, outcome);
            else {
                logger.error("{} {} — verify broker exposure and durable exit evidence", profilePrefix, outcome);
                TradingWebSocketHandler.broadcastActivity(profilePrefix + " " + outcome, "ERROR");
            }
        }
        eodPostCloseDate = date;
        eodPostCloseOutcome = outcome;
        nextEodPostCloseCheck = now.plus(Duration.ofMinutes(1));
        return outcome;
    }

    static Set<String> exitFirstOrder(List<String> targets, Collection<String> held) {
        Set<String> order = new LinkedHashSet<>();
        for (var symbol : targets) if (held.contains(symbol)) order.add(symbol);
        order.addAll(held);
        order.addAll(targets);
        return order;
    }

    // Optimistic upper bound only. No extra account calls, no model runs and no
    // approval to buy. Per-signal sizing and the final fresh-funds gate remain authoritative.
    double scanCeiling(JsonNode account, double equity, double buyingPower) {
        return com.trading.risk.WholeShareBudget.scanCeiling(config,equity,accountAmount(account,"cash"),
                Math.min(buyingPower,accountAmount(account,"non_marginable_buying_power")));
    }

    // Stable buckets preserve exit priority and strategy order within each bucket.
    // Keep every candidate: funds, risk or price can change before its turn.
    static Set<String> wholeShareOrder(Set<String> exitFirst, Collection<String> held,
            Map<String, Bar> prices, Map<String, Instant> fractional, double ceiling, Instant now) {
        return wholeShareOrder(exitFirst,held,prices,fractional,ceiling,now,null,null,0);
    }

    static Set<String> wholeShareOrder(Set<String> exitFirst, Collection<String> held,
            Map<String, Bar> prices, Map<String, Instant> fractional, double ceiling, Instant now,
            RankedUniverse.Snapshot snapshot, MarketRegime mode, double frictionBps) {
        if (!(ceiling > 0) || !Double.isFinite(ceiling)) return exitFirst;
        Set<String> ordered = new LinkedHashSet<>();
        List<String> possible = new ArrayList<>(), unknown = new ArrayList<>(), deferred = new ArrayList<>();
        for (String symbol : exitFirst) {
            if (held.contains(symbol)) {
                ordered.add(symbol);
                continue;
            }
            var bar = prices.get(symbol);
            var rejected = fractional.get(symbol);
            if (LiveBarQuality.assess(bar, now) != LiveBarQuality.FRESH) unknown.add(symbol);
            else if (bar.close() > ceiling || (rejected != null && !rejected.isAfter(now)
                    && !rejected.isBefore(now.minusSeconds(60)))) deferred.add(symbol);
            else possible.add(symbol);
        }
        if (snapshot!=null) snapshot.prioritize(possible,prices,ceiling,frictionBps,mode,now);
        ordered.addAll(possible);
        ordered.addAll(unknown);
        ordered.addAll(deferred);
        return ordered;
    }

    record CycleFunds(JsonNode account, double equity, double buyingPower) {}

    // Never infer available cash from a signal, an order acknowledgement or a mark.
    // A newly absent lot must have a confirmed full fill and no surviving orders.
    // Inconclusive evidence defers the candidate to a fresh reconciliation cycle.
    CycleFunds afterExitFunds(CycleFunds initial, String prefix) {
        if (reconciledInventory == null || reconciledInventory.isEmpty()) return initial;
        var exited = reconciledInventory.stream().filter(p -> p != null && p.isConfirmedLong())
                .map(Position::symbol).filter(s -> portfolio.getPosition(s).isEmpty()).toList();
        if (exited.isEmpty()) return initial;
        if (exitEvaluator.urgentIncidentBlocksEntries(prefix)) return null;
        for (var symbol : exited) {
            double fill = client.getConfirmedSellFillPrice(symbol);
            if (!Double.isFinite(fill) || fill <= 0 || database.hasOpenTrade(symbol, brokerName)
                    || database.hasPendingExitAmendment(brokerName, symbol)) return null;
        }
        var live = client.getPositions();
        var orders = client.getOpenOrders(null);
        if (live == null || orders == null || !orders.isArray() || orders.size() >= 500) return null;
        for (var position : live) {
            if (position == null || position.symbol() == null || !position.isConfirmedLong()
                    || exited.stream().anyMatch(s -> s.equalsIgnoreCase(position.symbol()))) return null;
        }
        for (var order : orders) {
            var symbol = order.path("symbol").textValue();
            if (symbol == null || symbol.isBlank() || exited.stream().anyMatch(s -> s.equalsIgnoreCase(symbol))) return null;
        }
        if (!live.isEmpty() && inspectLocalStops(live) != StopCheck.OBSERVED) return null;
        var fresh = readCycleFunds(client::getAccount, () -> {});
        if (!accountCanEnter(fresh.account()) || !isCanonicalBuyIdentity(sessionRiskAccountId)
                || !sessionRiskAccountId.equals(fresh.account().path("id").textValue())) return null;
        return new CycleFunds(fresh.account(), Math.min(initial.equity(), fresh.equity()), fresh.buyingPower());
    }

    static CycleFunds readCycleFunds(Supplier<JsonNode> accountReader, Runnable exitsOnFailure) {
        try {
            var account = accountReader.get();
            double equity = accountAmount(account, "equity");
            double buyingPower = accountAmount(account, "buying_power");
            if (!Double.isFinite(equity) || equity <= 0 || !Double.isFinite(buyingPower)) {
                throw new IllegalStateException("Broker account funds unavailable for this cycle");
            }
            return new CycleFunds(account, equity, buyingPower);
        } catch (RuntimeException unavailable) {
            exitsOnFailure.run();
            throw unavailable; // Abort the entry path and preserve the failed-cycle heartbeat semantics.
        }
    }

    private static double accountAmount(JsonNode account, String field) {
        var value = account == null ? null : account.get(field);
        return value != null && (value.isNumber() || value.isTextual())
            ? value.asDouble(Double.NaN) : Double.NaN;
    }

    private void checkExistingPositionExits(String profilePrefix) {
        checkExistingPositionExits(profilePrefix, false);
    }

    private void checkExistingPositionExits(String profilePrefix, boolean currentAnalysisAvailable) {
        // ========== CHECK ALL ALPACA POSITIONS FOR RISK EXITS ==========
        // CRITICAL: Run BEFORE portfolio halt so individual stop-losses still fire
        // even when the portfolio-level stop loss has been triggered
        // Only run during market hours — orders with extended_hours=false can't fill pre-market
        if (guardedRegularMarketOpen()) {
            if (client.hasDurableSellSafety()) {
                runLiveRiskScan(profilePrefix, verifiedUrgentClose(), false);
            } else {
                exitEvaluator.checkAllPositionsForRiskExits(profilePrefix);
            }

            // ========== CHECK ALL POSITIONS FOR PROFIT TARGETS ==========
            // CRITICAL: Check ALL positions for take-profit/stop-loss, not just current targets
            // This ensures positions from previous regimes are still monitored for exits
            // Runs before portfolio halt to guarantee protective exits always execute
            if (guardedRegularMarketOpen()) {
                if (!client.hasDurableSellSafety()) {
                    exitEvaluator.checkAllPositionsForProfitTargets(profilePrefix);
                } else if (currentAnalysisAvailable) {
                    var now = Instant.now();
                    var calendar = calendarForEod(now);
                    if (calendar != null && calendar.isPresent()) {
                        var session = calendar.get();
                        var cutoff = config.isEodExitEnabled() ? session.deadline() : session.close();
                        if (!now.isBefore(session.open()) && now.isBefore(cutoff)
                                && brokerConfirmsEodMarketOpen(session.close())) {
                            exitEvaluator.checkAllPositionsForProfitTargets(profilePrefix, cutoff);
                        }
                    }
                }
            }
        } else {
            logger.debug("{} Skipping risk/profit checks — market closed (orders can't fill)", profilePrefix);
        }
    }

    // Use one snapshot so both widgets see identical data and do not delay the
    // next entry/risk poll with an extra full pass through the broker.
    void broadcastDashboard(boolean isMarketOpen, double currentVix) {
        try {
            var analysis = marketAnalyzer.analyze(portfolio.getSymbols());
            if (analysis == null) return;
            broadcastSystemStatus(isMarketOpen, currentVix, analysis);
            var assetScores = analysis.assetScores();
            
            // Broadcast individual symbol updates for Asset Rankings widget
            for (var entry : assetScores.entrySet()) {
                var score = entry.getValue();
                TradingWebSocketHandler.broadcastMarketUpdate(
                    score.symbol(),
                    score.price(),
                    score.change(),
                    score.changePercent(),
                    score.volume(),
                    score.trend(),
                    score.overallScore(),
                    score.momentumScore(),
                    score.recommendation()
                );
            }
        } catch (Exception e) {
            logger.debug("[{}] Failed to broadcast market analysis", profile.name(), e);
        }
    }

    
    private void broadcastSystemStatus(boolean isMarketOpen, double currentVix, MarketAnalyzer.MarketAnalysis analysis) {
        try {
            var stats = database.getTradeStatistics();
            boolean volatilityOk = !entryRegimeUnknown && latestRegime != MarketRegime.HIGH_VOLATILITY;
            
            // Fetch current buying power from Alpaca
            double buyingPower = 0.0;
            try {
                var account = client.getAccount();
                buyingPower = account.get("buying_power").asDouble();
            } catch (Exception e) {
                logger.debug("[{}] Failed to fetch buying power", profile.name(), e);
            }
            
            // Broadcast system status for System Status widget
            TradingWebSocketHandler.broadcastSystemStatus(
                isMarketOpen,
                volatilityOk,
                config.getTradingMode(),
                portfolio.getActivePositionCount(),
                stats.totalPnL(),
                analysis.trend().toString(),
                currentVix,
                analysis.recommendation(),
                analysis.marketStrength(),
                stats.totalTrades(),
                stats.winRate(),
                buyingPower
            );
        } catch (Exception e) {
            logger.debug("[{}] Failed to broadcast system status", profile.name(), e);
        }
    }
    
    private static org.slf4j.MDC.MDCCloseable openDecisionTrace() {
        return org.slf4j.MDC.putCloseable("decision", java.util.UUID.randomUUID().toString());
    }

    private void tradeSymbol(String symbol, List<String> targetSymbols,
                            double equity, double buyingPower, MarketRegime regime, double currentVix, String profilePrefix) throws Exception {

        try (var trace = openDecisionTrace()) {
            try {
                evaluateSymbol(symbol, targetSymbols, equity, buyingPower, regime, currentVix, profilePrefix);
            } catch (Exception failure) {
                logger.warn("{} {} decision interrupted by {}", profilePrefix, symbol, failure.getClass().getSimpleName());
                throw failure;
            }
        }
    }

    private void executeSignalExit(String symbol, double price, TradePosition position, String prefix) throws Exception {
        var close = client.hasDurableSellSafety() ? verifiedUrgentClose() : null;
        try {
            exitEvaluator.handleSell(symbol, price, position, prefix, close);
        } catch (Exception failure) {
            if (client.hasDurableSellSafety()) {
                riskScanIncomplete = true;
                observed("RISK_SCAN_INCOMPLETE");
            }
            throw failure;
        }
    }

    private void evaluateSymbol(String symbol, List<String> targetSymbols, double equity, double buyingPower,
                                MarketRegime regime, double currentVix, String profilePrefix) throws Exception {
        // ========== SYMBOL BLACKLIST ==========
        // Hard block for IPOs, secondary offerings, or symbols with broker-imposed restrictions
        // (e.g. fractional trading disabled, no margin, no price history). Set SYMBOL_BLACKOUT=X,Y in config.
        var blacklist = config.getSymbolBlacklist();
        if (!blacklist.isEmpty() && blacklist.contains(symbol.toUpperCase())) {
            logger.info("{} {} BLACKLISTED — skipping (reason: SYMBOL_BLACKOUT config)", profilePrefix, symbol);
            riskGate.blockedBuys().put(symbol, "blacklisted (SYMBOL_BLACKOUT)");
            observed("BLACKLIST");
            return;
        }

        // Broadcast processing status for dashboard
        int symbolIndex = new ArrayList<>(targetSymbols).indexOf(symbol) + 1;
        int totalSymbols = targetSymbols.size();
        TradingWebSocketHandler.broadcastProcessingStatus(
            symbol, symbolIndex, totalSymbols, "ANALYSIS", "Processing " + symbol
        );
        
        var currentPosition = portfolio.getPosition(symbol);
        
        // Get current price
        var bar = currentPosition.isPresent() ? scanBar(symbol, true) : entryBar(symbol, "analysis");
        if (currentPosition.isPresent() && !acceptLiveBar(symbol, bar.orElse(null), "analysis")) return;
        if (bar.isEmpty()) return;
        var currentPrice = bar.get().close();
        
        // Get position quantity
        var qty = currentPosition.map(TradePosition::quantity).orElse(0.0);
        
        if (config.isEodExitEnabled() && client.hasDurableSellSafety() && !guardedRegularMarketOpen()) {
            observed("MARKET_CLOCK_UNKNOWN_OR_CLOSED");
            return;
        }

        // ========== ADVANCED RISK MANAGEMENT: MAX LOSS & TIME-BASED EXITS ==========
        if (currentPosition.isPresent() && qty > 0) {
            var pos = currentPosition.get();
            
            // Check 1: Max Loss Exit
            if (config.isMaxLossExitEnabled() && 
                pos.isMaxLossExceeded(currentPrice, config.getMaxLossPercent())) {
                
                double lossPercent = pos.getLossPercent(currentPrice);
                logger.warn("{} ⚠️ MAX LOSS EXIT: {} down {}% (limit: -{}%)",
                    profilePrefix, symbol, String.format("%.2f", lossPercent), String.format("%.1f", config.getMaxLossPercent()));

                try {
                    if (client.hasDurableSellSafety()) {
                        var cutoff = verifiedUrgentClose();
                        exitEvaluator.requireUrgentExitReady(profilePrefix, symbol, qty, cutoff);
                        client.placeEodSellBefore(symbol, qty, cutoff);
                    } else {
                        exitEvaluator.requireUrgentExitReady(profilePrefix, symbol, qty);
                        client.placeOrder(symbol, qty, "sell", "market", "day", null);
                    }
                    var filled = client.getOrderHistory(symbol, 50);
                    logger.info("{} Max-loss SELL confirmed at broker for {} (order history entries {})",
                        profilePrefix, symbol, filled == null ? 0 : filled.size());
                    // The reconciliation cycle records final broker fill price/P&L.
                    // Do not close a trade at the last quote or fabricate a fill.
                    return;
                } catch (Exception e) {
                    riskScanIncomplete = true;
                    observed("RISK_SCAN_INCOMPLETE");
                    logger.error("{} MAX LOSS SELL unresolved for {}. Inspect broker order status; no blind retry.",
                        profilePrefix, symbol, e);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] CRITICAL: max-loss SELL unconfirmed for %s; broker reconciliation required",
                            profile.name(), symbol), "ERROR");
                    return;
                }
            }

                        // Check 2: Time-Based Exit (if not profitable)
            if (pos.isHoldTimeLimitExceeded(config.getMaxHoldTimeHours())) {
                double pnl = pos.calculatePnL(currentPrice);
                
                // Only exit if position is losing or flat
                if (pnl <= 0) {
                    logger.warn("{} ⏰ TIME-BASED EXIT: {} held for {} hours (limit: {})", 
                        profilePrefix, symbol, pos.getHoursHeld(), config.getMaxHoldTimeHours());
                    
                    try {
                        exitEvaluator.cancelExistingOrders(profilePrefix, symbol);
                    var deadline = client.hasDurableSellSafety() ? verifiedUrgentClose() : null;
                    exitEvaluator.submitDiscretionaryExit(symbol, qty, deadline);
                    double realized = client.hasDurableSellSafety()
                            ? client.getConfirmedSellFillPrice(symbol) : currentPrice;
                    pnl = pos.calculatePnL(realized);
                    database.closeTrade(symbol, Instant.now(), realized, pnl, brokerName, "max_hold_time");
                    portfolio.setPosition(symbol, Optional.empty());
                    exitEvaluator.clearPositionTracking(symbol);
                    exitEvaluator.applyPostExitCooldown(symbol, realized, pnl, profilePrefix, "time-based");

                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] TIME-BASED EXIT: %s (held %d hours)",
                                profile.name(), symbol, pos.getHoursHeld()),
                            "INFO"
                        );

                        return;
                    } catch (Exception e) {
                        logger.error("{} Failed to place time-based exit order for {}", profilePrefix, symbol, e);
                    if (client.hasDurableSellSafety()) {
                        riskScanIncomplete = true;
                        observed("RISK_SCAN_INCOMPLETE");
                        return; // A second signal is not authority to retry this SELL.
                    }
                    }
                }
            }
        }
        
        // Give StrategyManager current VIX so it can adjust thresholds (e.g. inverse ETF
        // MACD threshold scales with volatility — lower in calm WEAK_BEAR markets).
        strategyManager.setLatestVix(currentVix);

        // Evaluate strategy using regime
        var signal = entryCycle != null && currentPosition.isEmpty()
                ? entryCycle.signal(() -> {
                    var base = strategyManager.evaluate(symbol, currentPrice, qty, regime);
                    if (testSimulator != null || engineUniverse == null) return base;
                    var pick = engineUniverse.take(engineSnapshot,symbol,regime,entryCycle.through());
                    // A sparse minute tail can be fresh yet predate the confirmation.
                    boolean lagged = pick != null && bar.get().timestamp().plusSeconds(60).isBefore(pick.end());
                    if (lagged) observed("SCAN_LAGGED_MINUTE");
                    var routed = strategyManager.routeRanked(symbol,currentPrice,regime,base,lagged ? null : pick);
                    if (pick == null && engineSnapshot != null && engineSnapshot.picks().containsKey(symbol))
                        strategyManager.repeatedSlot();
                    return routed;
                })
                : strategyManager.evaluate(symbol, currentPrice, qty, regime);
        // Held symbols still receive every risk and strategy exit. A possible add
        // must be a distinct closed event and cannot use an unknown regime.
        if (currentPosition.isPresent() && entryCycle != null
                && (signal instanceof TradingSignal.Buy || signal instanceof TradingSignal.ScalpBuy)) {
            var add = entryCycle.next(symbol, List.of(bar.get()), Instant.now(), entryEvents);
            if (add.outcome() != DecisionCycle.Outcome.NEW_BAR) {
                observed("EVENT_" + add.outcome().name());
                signal = new TradingSignal.Hold("No new eligible add event");
            }
        }
        // Only a routed first long in the researched main ETF universe may be narrowed.
        // Historical EXPECTANCY is diagnostic. It can neither originate nor veto a trade.
        EtfEconomics.Assessment model=null;
        if (signal instanceof TradingSignal.Buy && qty==0 && currentPosition.isEmpty()
                && testSimulator==null && entryCycle!=null && profile.isMainProfile()
                && "alpaca".equalsIgnoreCase(brokerName) && EtfEconomics.inUniverse(symbol)
                && profile.bullishSymbols().contains(symbol) && !config.getInverseEtfSymbols().contains(symbol)) {
            var pick=engineSnapshot==null ? null : engineSnapshot.picks().get(symbol);
            var decision=EtfEconomics.admit(pick,symbol,regime,Instant.now());
            observed(decision.code());
            model=decision.model();
            if (model==null) signal=new TradingSignal.Hold(decision.code());
        }
        evaluatedSymbols++;
        observed(StrategyManager.decisionCode(signal));
        if (currentPosition.isEmpty() && entryCycle != null) {
            for (var gate : strategyManager.entryGates()) observed("RULE_" + gate.name());
            for (var gate : strategyManager.shadowGates()) observed("PROBE_" + gate.name());
        }
        var audit = strategyManager.lastMtfAudit();
        if (audit != null && currentPosition.isEmpty() && entryCycle != null)
            observed(audit.code() + (signal instanceof TradingSignal.Buy ? "_LIVE_BUY" : "_LIVE_OTHER"));
        if (signal instanceof TradingSignal.Hold) holdDecisions++;
        else if (signal instanceof TradingSignal.Sell) sells++;
        else buys++;
        
        logger.info("{} {} strategy_decision={} reason={} bar_time={}", profilePrefix, symbol,
            signal.toAction(), signal.reason(), bar.get().timestamp());

        // Re-check regular market hours after potentially slow strategy analysis.
        if (config.isEodExitEnabled() && client.hasDurableSellSafety() && !guardedRegularMarketOpen()) {
            observed("MARKET_CLOCK_UNKNOWN_OR_CLOSED");
            return;
        }

        // Handle signal
        if (signal instanceof TradingSignal.ScalpBuy scalpBuy && qty == 0) {
            // Scalp entry: tight SL/TP carried in the signal itself.
            // Bypasses add-to-position logic — scalps are flat-in / flat-out only.
            if (database.hasOpenTrade(symbol, brokerName)) {
                observed("DB_OPEN");
                logger.info("{} {} skipping SCALP BUY — open DB record exists", profilePrefix, symbol);
            } else {
                // Reset static counter if day has rolled over
                java.time.LocalDate today = java.time.LocalDate.now();
                if (!today.equals(riskGate.scalpCountDate())) {
                    riskGate.staticScalpDailyCount().set(0);
                    riskGate.setScalpCountDate(today);
                }
                scalpOverrides = new Double[]{scalpBuy.stopLossPercent(), scalpBuy.takeProfitPercent()};
                try {
                    handleBuy(symbol, bar.get(), equity, buyingPower, currentVix, regime, profilePrefix);
                } finally {
                    scalpOverrides = null;
                }
                commitScalpIfExecuted(symbol);
            }
        } else if (signal instanceof TradingSignal.Buy buy) {
            // Only buy if symbol is target for current regime
            boolean isTarget = targetSymbols.contains(symbol);
            if (!isTarget && qty == 0) {
                logger.info("{} Skipping BUY for {} (not target for current VIX)",
                    profilePrefix, symbol);
                observed("OFF_TARGET");
                return;
            }

            // Allow buying if:
            // 1. We don't have a position (qty == 0) AND no open DB record, OR
            // 2. We have a position but BUY signal is strong AND position is under tier max
            if (qty == 0) {
                // DB gate: block entry if an open trade already exists in the DB for this symbol.
                // This prevents duplicate entries after a restart when the in-memory portfolio
                // is empty but broker positions aren't yet filled.
                if (database.hasOpenTrade(symbol, brokerName)) {
                    observed("DB_OPEN");
                    logger.info("{} {} skipping BUY — open DB record exists (pending/filled position)",
                        profilePrefix, symbol);
                    return;
                }
                handleBuy(symbol, bar.get(), equity, buyingPower, currentVix, regime, profilePrefix, model);
            } else if (isTarget && buyingPower > 1.0) {
                // Guard: don't add to position if it already exceeds tier max
                double currentPositionValue = qty * currentPrice;
                double tierMaxValue = equity * com.trading.risk.CapitalTierManager.getParameters(equity).maxPositionPercent();
                int openEntries = database.countOpenTrades(symbol, brokerName);
                if (openEntries >= MAX_OPEN_ENTRIES_PER_SYMBOL) {
                    observed("ENTRY_CAP");
                    logger.info("{} Skipping add-to-position for {} — at hard cap ({}/{} open entries)",
                        profilePrefix, symbol, openEntries, MAX_OPEN_ENTRIES_PER_SYMBOL);
                } else if (currentPositionValue >= tierMaxValue) {
                    observed("POSITION_CAP");
                    logger.info("{} Skipping add-to-position for {} — already at tier max (${} / ${})",
                        profilePrefix, symbol,
                        String.format("%.2f", currentPositionValue),
                        String.format("%.2f", tierMaxValue));
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] ⛔ ADD BLOCKED: %s position $%.0f exceeds tier max $%.0f (%.0f%%)",
                            profile.name(), symbol, currentPositionValue, tierMaxValue,
                            com.trading.risk.CapitalTierManager.getParameters(equity).maxPositionPercent() * 100),
                        "INFO"
                    );
                } else {
                    handleBuy(symbol, bar.get(), equity, buyingPower, currentVix, regime, profilePrefix);
                }
            } else {
                observed("EXISTING_POSITION");
                logger.info("{} Skipping BUY for {} (already have position, low buying power: ${})",
                    profilePrefix, symbol, String.format("%.2f", buyingPower));
            }
        } else if (signal instanceof TradingSignal.Sell sell) {
            if (qty > 0) {
                if (currentPosition.isEmpty()) {
                    // Broker reports position but portfolio has no record: stale state after restart.
                    // checkAllPositionsForRiskExits handles untracked positions for loss protection.
                    logger.warn("{} {} SELL skipped — position not tracked (post-restart state)", profilePrefix, symbol);
                    return;
                }
                TradePosition position = currentPosition.get();
                double lossPercent = position.getLossPercent(currentPrice);
                double emergencyThreshold = config.getEmergencyStopLossPercent();

                // EMERGENCY STOP-LOSS: bypass hold-time and PDT if loss exceeds emergency threshold
                if (lossPercent <= -emergencyThreshold) {
                    logger.warn("{} {} EMERGENCY STOP-LOSS: loss {}% exceeds -{}% threshold — bypassing hold-time restriction",
                        profilePrefix, symbol, String.format("%.2f", lossPercent), String.format("%.1f", emergencyThreshold));
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] 🚨 EMERGENCY SELL: %s loss %.2f%% exceeds -%.1f%% threshold",
                            profile.name(), symbol, lossPercent, emergencyThreshold),
                        "ERROR"
                    );
                    executeSignalExit(symbol, currentPrice, position, profilePrefix);
                    return;
                }

                // ========== FIX 1: PROFIT GATE ON MOMENTUM SELL ==========
                // When position is profitable but below the breakeven trigger, the trailing stop
                // is already managing the exit. Momentum SELL at this point exits winners too early
                // (avg +0.22% vs +0.58% when trailing stop manages). Suppress SELL and let the
                // trailing stop handle the exit once the position matures past the breakeven level.
                double breakevenTriggerPct = config.getBreakevenTriggerPercent();
                if (lossPercent > 0 && lossPercent < breakevenTriggerPct) {
                    logger.info("{} {}: Momentum SELL suppressed — +{}% (below breakeven gate {}%), trailing stop managing",
                        profilePrefix, symbol,
                        String.format("%.2f", lossPercent),
                        String.format("%.1f", breakevenTriggerPct));
                    exitEvaluator.updateTrailingStop(symbol, currentPrice, position, profilePrefix);
                    return;
                }

                // ========== FIX 2: MIN-HOLD BYPASS FOR LOSING POSITIONS ==========
                // The 1-hour min-hold is for PDT compliance on profitable/flat positions.
                // When a position is clearly losing (-0.25%), holding for 1 hour compounds the
                // damage — let momentum SELL cut losses immediately without waiting for min-hold.
                if (lossPercent <= -0.25) {
                    logger.info("{} {}: Early loss cut — {}%, bypassing min-hold restriction",
                        profilePrefix, symbol, String.format("%.2f", lossPercent));
                    executeSignalExit(symbol, currentPrice, position, profilePrefix);
                    return;
                }

                // Check if position has been held long enough (PDT compliance)
                int minHoldHours = config.getMinHoldTimeHours();
                if (!position.canSell(minHoldHours)) {
                    long hoursHeld = position.getHoursHeld();
                    logger.info("{} {}: Cannot sell yet - held {} hours (min: {} hours)",
                        profilePrefix, symbol, hoursHeld, minHoldHours);
                    logger.info("{} {}: PDT Protection - waiting {} more hours",
                        profilePrefix, symbol, minHoldHours - hoursHeld);
                    return; // Keep position, don't sell yet
                }

                logger.info("{} {}: SELL signal - {} (held {} hours)",
                    profilePrefix, symbol, sell.reason(), position.getHoursHeld());

                // Check PDT protection
                // Assuming 'pdtProtection' is a member variable of the class
                if (!pdtProtection.canTrade(symbol, true, equity)) {
                    logger.warn("{} {}: SELL blocked by PDT protection", profilePrefix, symbol);
                    return;
                }
                executeSignalExit(symbol, currentPrice, currentPosition.get(), profilePrefix);
            }
        } else {
            // HOLD - update trailing stop if position exists
            if (currentPosition.isPresent()) {
                exitEvaluator.updateTrailingStop(symbol, currentPrice, currentPosition.get(), profilePrefix);
            }
        }
    }
    
    /**
     * Lightweight scalp-only pass over high-liquidity symbols not in the current main batch.
     * Calls ScalpStrategy directly — skips the full MTF/regime analysis — so it's fast enough
     * to run on 5-9 additional symbols every 20-second cycle without rate-limit pressure.
     */
    private void runScalpPriorityScan(Set<String> alreadyProcessed, double equity, double buyingPower,
                                      MarketRegime regime, double currentVix, String profilePrefix) {
        if (regime == com.trading.analysis.MarketRegimeDetector.MarketRegime.STRONG_BEAR
                || regime == com.trading.analysis.MarketRegimeDetector.MarketRegime.HIGH_VOLATILITY
                || (config.isScalpRangeBoundDisabled()
                    && regime == com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND)) {
            return;
        }
        int maxPositions = config.getMaxPositionsAtOnce();
        for (String symbol : config.getScalpSymbols()) {
            if (alreadyProcessed.contains(symbol)) continue; // already scanned this cycle
            if (portfolio.getActivePositionCount() >= maxPositions) break; // at capacity
            try (var trace = openDecisionTrace()) {
                double qty = portfolio.getPosition(symbol).map(com.trading.risk.TradePosition::quantity).orElse(0.0);
                if (qty > 0) continue; // already have position in this symbol
                var bar = entryBar(symbol, "scalp");
                if (bar.isEmpty()) continue;
                double price = bar.get().close();

                var signal = entryCycle == null ? strategyManager.evaluateScalpOnly(symbol, price, qty, regime)
                        : entryCycle.signal(() -> strategyManager.evaluateScalpOnly(symbol, price, qty, regime));
                evaluatedSymbols++;
                observed(StrategyManager.decisionCode(signal));
                if (signal instanceof TradingSignal.Hold) holdDecisions++;
                else if (signal instanceof TradingSignal.Sell) sells++;
                else buys++;
                logger.info("{} {} scalp_decision={} reason={} bar_time={}", profilePrefix, symbol,
                    signal.toAction(), signal.reason(), bar.get().timestamp());
                for (var gate : strategyManager.entryGates()) observed("RULE_" + gate.name());
                if (signal instanceof TradingSignal.Buy) observed("SCALP_ONLY");
                if (!(signal instanceof TradingSignal.ScalpBuy scalpBuy)) continue;
                if (database.hasOpenTrade(symbol, brokerName)) {
                    observed("DB_OPEN");
                    logger.info("{} {} skipping SCALP BUY — open DB record exists", profilePrefix, symbol);
                    continue;
                }

                java.time.LocalDate today = java.time.LocalDate.now();
                if (!today.equals(riskGate.scalpCountDate())) {
                    riskGate.staticScalpDailyCount().set(0);
                    riskGate.setScalpCountDate(today);
                }
                scalpOverrides = new Double[]{scalpBuy.stopLossPercent(), scalpBuy.takeProfitPercent()};
                try {
                    handleBuy(symbol, bar.get(), equity, buyingPower, currentVix, regime, profilePrefix);
                } finally {
                    scalpOverrides = null;
                }
                commitScalpIfExecuted(symbol);
            } catch (Exception e) {
                symbolErrors++;
                logger.debug("{} Scalp priority check failed for {}: {}", profilePrefix, symbol, e.getMessage());
            }
        }
    }

    /**
     * Consume the scalp daily slot + symbol cooldown only if handleBuy really opened a position
     * (it tracks the position as its last step; every rejection path returns before that). Both
     * the dashboard counter (riskGate) and the strategy's own daily cap/cooldown are committed here
     * instead of when the signal is generated — see ScalpStrategy.commitEntry.
     */
    private void commitScalpIfExecuted(String symbol) {
        if (portfolio.getPosition(symbol).isPresent()) {
            riskGate.staticScalpDailyCount().incrementAndGet();
            strategyManager.commitScalpEntry(symbol);
        }
    }

    /** Temporary P0 guard until fractional fill-driven stop placement is implemented. */
    static boolean isFractionalQuantity(double quantity) {
        return !Double.isFinite(quantity) || quantity <= 0.0 ||
            Math.abs(quantity - Math.rint(quantity)) > 0.0000001;
    }

    /** Fail closed on an unsuccessful or missing bracket acknowledgement. */
    static boolean bracketSubmissionUnconfirmed(com.trading.api.model.BracketOrderResult result) {
        return result == null || !result.success() || !result.hasBracketProtection();
    }

    /** Round down only; never increase the sized capital/risk budget to obtain a bracket. */
    static double wholeShareQuantity(double sizedQuantity) {
        return Double.isFinite(sizedQuantity) && sizedQuantity > 0.0 ? Math.floor(sizedQuantity) : 0.0;
    }

    /**
     * Final whole-share cap against a newly read account and the actual selected entry price.
     * The wire limit is rounded to cents. Use the more conservative of it and the reference
     * price; for market orders the reference plus the existing buying-power buffer is only
     * an estimate (the broker remains authoritative for the actual execution price).
     */
    static double finalAffordableWholeShares(double requestedShares, double riskSizedShares,
            double referencePrice, Double limitPrice, double stopLoss, double takeProfit,
            double sizingEquity, JsonNode freshAccount, double reservePct) {
        if (!finalFundsAvailable(freshAccount) || !Double.isFinite(sizingEquity) || sizingEquity <= 0.0
                || !Double.isFinite(referencePrice) || referencePrice <= 0.0
                || !Double.isFinite(riskSizedShares) || riskSizedShares <= 0.0
                || !Double.isFinite(stopLoss) || stopLoss <= 0.0 || stopLoss >= referencePrice
                || !Double.isFinite(takeProfit) || takeProfit <= referencePrice
                || (limitPrice != null && (!Double.isFinite(limitPrice) || limitPrice <= 0.0))) {
            return 0.0;
        }
        double wireLimit = limitPrice == null ? referencePrice : BigDecimal.valueOf(limitPrice)
            .setScale(2, java.math.RoundingMode.HALF_UP).doubleValue();
        if (wireLimit <= 0.0) return 0.0;
        double costPrice = Math.max(referencePrice, wireLimit);
        double wireStop = BigDecimal.valueOf(stopLoss).setScale(2, java.math.RoundingMode.HALF_UP).doubleValue();
        double wireTarget = BigDecimal.valueOf(takeProfit).setScale(2, java.math.RoundingMode.HALF_UP).doubleValue();
        if (wireStop <= 0.0 || wireStop >= Math.min(referencePrice, wireLimit) || wireTarget <= costPrice) {
            return 0.0;
        }
        double equity = accountAmount(freshAccount, "equity");
        double cash = accountAmount(freshAccount, "cash");
        double buyingPower = accountAmount(freshAccount, "buying_power");
        double nonMarginBuyingPower = accountAmount(freshAccount, "non_marginable_buying_power");
        double maxShares = com.trading.risk.CapitalAllocation.maxCashFundedShares(
            costPrice, equity, cash, Math.min(buyingPower, nonMarginBuyingPower), reservePct);
        double sizingTierBudget = sizingEquity *
            com.trading.risk.CapitalTierManager.getParameters(sizingEquity).maxPositionPercent();
        double freshTierBudget = equity *
            com.trading.risk.CapitalTierManager.getParameters(equity).maxPositionPercent();
        // Never expand the amount or the loss-at-stop budget approved by earlier fixed,
        // adaptive, VIX, ATR, and risk-parity sizing. If equity dropped while sizing, scale
        // those budgets down; count a rounded-down stop conservatively as additional risk.
        double equityScale = Math.min(1.0, equity / sizingEquity);
        double approvedNotional = riskSizedShares * referencePrice * equityScale;
        double approvedStopRisk = riskSizedShares * (referencePrice - stopLoss) * equityScale;
        double boundedNotional = Math.min(approvedNotional, Math.min(sizingTierBudget, freshTierBudget));
        double costStopDistance = costPrice - Math.min(stopLoss, wireStop);
        double capitalCapped = PositionSizer.capQuantityToNotional(requestedShares, boundedNotional, costPrice);
        double riskCapped = PositionSizer.capQuantityToNotional(capitalCapped, approvedStopRisk, costStopDistance);
        return wholeShareQuantity(Math.min(maxShares, riskCapped));
    }

    private static boolean finalFundsAvailable(JsonNode account) {
        double equity = accountAmount(account, "equity");
        double cash = accountAmount(account, "cash");
        double buyingPower = accountAmount(account, "buying_power");
        double nonMarginBuyingPower = accountAmount(account, "non_marginable_buying_power");
        return Double.isFinite(equity) && equity > 0.0 && Double.isFinite(cash)
            && Double.isFinite(buyingPower) && buyingPower >= 0.0
            && Double.isFinite(nonMarginBuyingPower) && nonMarginBuyingPower >= 0.0;
    }

    /** NaN means funds unavailable; zero means the known funds cannot support a whole-share buy. */
    double refreshFinalBuyQuantity(double requestedShares, double riskSizedShares, double referencePrice,
            Double limitPrice, double stopLoss, double takeProfit, double sizingEquity) {
        JsonNode freshAccount;
        try {
            freshAccount = client.getAccount();
        } catch (RuntimeException unavailable) {
            return Double.NaN;
        }
        if (!finalFundsAvailable(freshAccount) || !isCanonicalBuyIdentity(sessionRiskAccountId)
                || !sessionRiskAccountId.equals(freshAccount.path("id").textValue())) {
            return Double.NaN;
        }
        return finalAffordableWholeShares(requestedShares, riskSizedShares, referencePrice, limitPrice,
            stopLoss, takeProfit, sizingEquity, freshAccount, config.getSmartCapitalReservePercent());
    }

    /**
     * The tracked client order identifier is the only ID available from submission.
     * Do not book a BUY from a contradictory response (including another order
     * with the same symbol or a different side). No accepted response is a fill.
     */
    static double verifiedBuyFillPrice(JsonNode order, String clientOrderId, String symbol, double expectedQuantity) {
        if (order == null || !order.isObject() || !isCanonicalBuyIdentity(clientOrderId)
            || !isCanonicalBuyIdentity(symbol) || !Double.isFinite(expectedQuantity) || expectedQuantity <= 0.0
            || !clientOrderId.equals(order.path("client_order_id").textValue())
            || !isCanonicalBuyIdentity(order.path("id").textValue())
            || !symbol.equals(order.path("symbol").textValue())
            || !"buy".equals(order.path("side").textValue())
            || !"filled".equals(order.path("status").textValue())
            || !exactBuyQuantity(order.path("qty"), expectedQuantity)
            || !exactBuyQuantity(order.path("filled_qty"), expectedQuantity)) {
            return Double.NaN;
        }
        try {
            double price = Double.parseDouble(order.path("filled_avg_price").asText("NaN"));
            return Double.isFinite(price) && price > 0.0 ? price : Double.NaN;
        } catch (NumberFormatException malformed) {
            return Double.NaN;
        }
    }

    /** A broker position alone is not proof that it came from our durable BUY.
     * Link only the exact order, side, symbol and cumulative fill/position quantity and average.
     * An active partial keeps the journal unresolved, with no finalized FAST exit classification.
     */
    static Optional<TradeDatabase.RecoveredEntryFill> verifiedRecoveredEntry(
            TradeDatabase.BrokerEntryIntent intent, JsonNode order, Position position, Instant observedAt) {
        if (intent==null || order==null || position==null || observedAt==null || !order.isObject()
                || !isCanonicalBuyIdentity(intent.clientOrderId())
                || !isCanonicalBuyIdentity(order.path("id").textValue())
                || !intent.clientOrderId().equals(order.path("client_order_id").textValue())
                || !intent.symbol().equals(position.symbol()) || !intent.symbol().equals(order.path("symbol").textValue())
                || !"buy".equals(order.path("side").textValue()) || !position.isConfirmedLong()
                || !Double.isFinite(intent.intendedQty()) || intent.intendedQty()<=0
                || !exactBuyQuantity(order.path("qty"),intent.intendedQty())
                || !exactBuyQuantity(order.path("filled_qty"),position.quantity())
                || !exactBuyQuantity(order.path("filled_avg_price"),position.avgEntryPrice())) return Optional.empty();
        String status = order.path("status").textValue();
        boolean full = "filled".equals(status) && position.quantity()==intent.intendedQty();
        boolean terminalPartial = ("canceled".equals(status) || "expired".equals(status))
                && position.quantity()<intent.intendedQty();
        boolean terminal = full || terminalPartial;
        if (!terminal && !("partially_filled".equals(status) && position.quantity()<intent.intendedQty()))
            return Optional.empty();
        // A restart-safe observation time cannot predate the actual fill.
        // Use broker filled_at when complete and valid; partial fills may not expose it.
        Instant time = observedAt;
        if (terminal && order.path("filled_at").isTextual()) {
            try {
                time = Instant.parse(order.path("filled_at").textValue());
                if (time.isAfter(observedAt)) return Optional.empty();
                if (order.path("submitted_at").isTextual()
                        && time.isBefore(Instant.parse(order.path("submitted_at").textValue()))) return Optional.empty();
            } catch (java.time.DateTimeException invalid) { return Optional.empty(); }
        }
        return Optional.of(new TradeDatabase.RecoveredEntryFill(order.path("id").textValue(),
                position.quantity(),position.avgEntryPrice(),time,terminal));
    }

    private final java.util.Set<String> reportedRecoveryRiskConflicts = new java.util.HashSet<>();

    private boolean reconcileOwnedEntry(TradeDatabase.BrokerEntryIntent intent,
            TradeDatabase.ReconciliationLot lot, Position pos, Set<String> refreshed, Set<String> unresolved) {
        // Read only the exact journaled order. Do not infer identity from symbol/quantity alone.
        Optional<TradeDatabase.RecoveredEntryFill> fill;
        try {
            fill = verifiedRecoveredEntry(intent,client.getOrderByClientOrderId(intent.clientOrderId()),
                    pos,Instant.now());
        } catch (RuntimeException unavailable) {
            unresolved.add(pos.symbol());
            return false;
        }
        if (fill.isEmpty()) {
            unresolved.add(pos.symbol());
            return false;
        }
        // Exact fill identity is not permission to invent new risk parameters.
        // Preserve the journal, block additional exposure, and explicitly alert
        // the operator when ordinary lot/protection recovery cannot proceed.
        if (!Double.isFinite(intent.stopLoss()) || intent.stopLoss()<=0
                || !Double.isFinite(intent.takeProfit()) || intent.takeProfit()<=fill.get().price()) {
            unresolved.add(pos.symbol());
            if (reportedRecoveryRiskConflicts.add(pos.symbol())) {
                String message = "Verified broker BUY for " + pos.symbol()
                        + ": original risk levels conflict with actual fill. "
                        + "New entries blocked; automatic lot recovery/protection not verified. "
                        + "Operator must inspect broker position and surviving protection.";
                logger.error("{}",message);
                TradingWebSocketHandler.broadcastActivity(message,"ERROR");
            }
            return false;
        }
        if (!database.reconcileRecoveredEntry(intent,lot,profile.name(),fill.get())) {
            unresolved.add(pos.symbol());
            return false;
        }
        reportedRecoveryRiskConflicts.remove(pos.symbol());
        // The exact acknowledgement and lot observation committed together.
        refreshed.add(pos.symbol());
        if (!fill.get().terminal()) unresolved.add(pos.symbol());
        return fill.get().terminal();
    }

    private static boolean isCanonicalBuyIdentity(String value) {
        return value != null && !value.isBlank() && value.equals(value.strip());
    }

    private static boolean exactBuyQuantity(JsonNode node, double expectedQuantity) {
        if (!node.isNumber() && !node.isTextual()) return false;
        try {
            // Decimal comparison avoids rounding away tiny order-quantity contradictions.
            return new BigDecimal(node.asText()).compareTo(BigDecimal.valueOf(expectedQuantity)) == 0;
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    /** One live lot per symbol; ambiguous or larger inventory belongs to reconciliation. */
    static boolean confirmsWholeBuyPosition(List<Position> positions, String symbol, double expectedQuantity) {
        if (positions == null || !isCanonicalBuyIdentity(symbol)
            || !Double.isFinite(expectedQuantity) || expectedQuantity <= 0.0) return false;
        Position matching = null;
        for (Position position : positions) {
            if (position == null || position.symbol() == null) return false;
            if (!symbol.equalsIgnoreCase(position.symbol().strip())) continue;
            if (matching != null || !symbol.equals(position.symbol())) return false;
            matching = position;
        }
        return matching != null && matching.isConfirmedLong() && matching.quantity() == expectedQuantity;
    }

    boolean claimFinalBuyIntent(String symbol, String orderId, double quantity, double stop, double target) {
        return claimFinalBuyIntent(symbol, orderId, quantity, stop, target, null);
    }

    boolean claimFinalBuyIntent(String symbol, String orderId, double quantity, double stop, double target,
                                EtfEconomics.Band band) {
        if (config.isCircuitBreakerEnabled()) {
            var breaker = riskGate.circuitBreakers().get(brokerName);
            if (breaker == null || breaker.shouldHaltEntries()) return false;
            var session = breaker.sessionStartedAt();
            if (!session.toLocalDate().equals(java.time.LocalDate.now(session.getZone()))) return false;
            if ("alpaca".equalsIgnoreCase(brokerName)) {
                if (sessionRiskAccountId == null || sessionRiskAccountId.isBlank()) return false;
                return band == null
                        ? database.claimEntryIntentUnlessTripped(brokerName, sessionRiskAccountId,
                            session.toLocalDate(), symbol, orderId, quantity, stop, target)
                        : database.claimEntryIntentUnlessTripped(brokerName, sessionRiskAccountId,
                            session.toLocalDate(), symbol, orderId, quantity, stop, target, band.name());
            }
        }
        return band == null
                ? database.claimBrokerEntryIntent(brokerName, symbol, orderId, quantity, stop, target)
                : database.claimBrokerEntryIntent(brokerName, symbol, orderId, quantity, stop, target, band.name());
    }

    static boolean validEtfEvidence(String symbol, MarketRegime regime, EtfEconomics.Assessment model,
                                    RankedUniverse.Pick evidence, Instant now) {
        if (model == null) return true;
        try {
            return model.equals(EtfEconomics.admit(evidence,symbol,regime,now).model());
        } catch (RuntimeException malformed) { return false; }
    }

    // Last caller-owned check, after potentially slow validation and diagnostics.
    // Only this invocation knows that this exact intent has never reached the broker.
    boolean validateUnsubmittedEtf(String symbol, String orderId, MarketRegime regime,
                                   EtfEconomics.Assessment model, RankedUniverse.Pick evidence, Instant now) {
        if (validEtfEvidence(symbol,regime,model,evidence,now)) return true;
        database.releaseBrokerEntryIntent(brokerName,symbol,orderId);
        observed("ETF24_STALE");
        return false;
    }

    // SQLite admission can wait for a lock. Only release our own never-submitted intent.
    boolean validateUnsubmittedBuy(String symbol, String orderId, Bar bar) {
        if (acceptLiveBar(symbol, bar, "submission")) return true;
        database.releaseBrokerEntryIntent(brokerName, symbol, orderId);
        return false;
    }

    // Re-evaluate after slow sizing and after SQLite admission. Never reuse a
    // signal under a different regime, even if the new regime permits entries.
    boolean entryRegimeStillValid(MarketRegime scanned, double sizingVix) {
        try {
            EntryRegimePolicy.Decision decision;
            MarketRegimeDetector.VolatilitySource source;
            double refreshed;
            if (config.isRegimeDetectionEnabled()) {
                var analysis = regimeDetector.getCurrentRegime();
                decision = EntryRegimePolicy.resolve(analysis, config.getMinRegimeConfidence());
                source = analysis.volatilitySource();
                refreshed = analysis.vix();
            } else {
                var quote = volatilityFilter.currentObservation();
                decision = EntryRegimePolicy.simple(quote);
                source = quote.source();
                refreshed = quote.hasIndex() ? quote.vix() : 20.0;
            }
            // The same enum may span multiple sizing buckets and VIX veto thresholds.
            if (!entryRegimeUnknown && decision.admits(scanned)
                    && source == scanSource && refreshed == sizingVix) return true;
            observed(!decision.known() || entryRegimeUnknown ? "BUY_RECHECK_UNKNOWN" :
                    decision.regime() == MarketRegime.HIGH_VOLATILITY ? "BUY_RECHECK_EXIT_ONLY" : "BUY_RECHECK_CHANGED");
        } catch (RuntimeException unavailable) {
            observed("BUY_RECHECK_UNKNOWN");
        }
        return false;
    }

    private void handleBuy(String symbol, Bar referenceBar, double equity,
                          double buyingPower, double currentVix, MarketRegime regime, String profilePrefix) throws Exception {

        handleBuy(symbol,referenceBar,equity,buyingPower,currentVix,regime,profilePrefix,null);
    }

    private void handleBuy(String symbol, Bar referenceBar, double equity, double buyingPower,
                           double currentVix, MarketRegime regime, String profilePrefix,
                           EtfEconomics.Assessment model) throws Exception {
        final RankedUniverse.Pick etfEvidence = model == null || engineSnapshot == null
                ? null : engineSnapshot.picks().get(symbol);
        if (entryRegimeUnknown || regime == null || regime == MarketRegime.HIGH_VOLATILITY) {
            observed(entryRegimeUnknown || regime == null ? "BUY_REGIME_UNKNOWN" : "BUY_REGIME_EXIT_ONLY");
            return;
        }
        if (riskScanIncomplete || unverifiedSubmission) {
            observed(unverifiedSubmission ? "ENTRY_INTENT_UNKNOWN" : "ENTRY_HELD_DATA");
            return;
        }
        if (coverUnknown) {
            observed(com.trading.ops.EntryBlockCode.STOP_UNVERIFIED.code());
            return;
        }
        boolean realized = scanSource == MarketRegimeDetector.VolatilitySource.SPY_REALIZED;
        if (realized && !EntryRegimePolicy.conservativeLong(symbol, profile.bullishSymbols(),
                profile.bearishSymbols(), portfolio.getPosition(symbol).isPresent()
                        || database.hasOpenTrade(symbol, brokerName), scalpOverrides != null, regime)) {
            observed("BUY_REALIZED_RESTRICTED");
            return;
        }
        // Reject stale/invalid data before even checking broker-dependent timing.
        if (!acceptLiveBar(symbol, referenceBar, "entry")) return;
        if (client.hasDurableSellSafety() && config.isEodExitEnabled() && !isGoodEntryTime()) {
            observed("EOD_ENTRY_WINDOW");
            return;
        }
        double currentPrice = referenceBar.close();

        // A cycle may have passed the outer guard before an operator paused it.
        if (com.trading.bot.TradingBot.isTradingPaused()) {
            logger.info("{} {} BUY skipped — trading paused", profilePrefix, symbol);
            observed("PAUSED");
            return;
        }

        refreshExpectancy(Instant.now());
        // ========== DOUBLE-ENTRY RACE GUARD (cross-profile safe) ==========
        // putIfAbsent is atomic: whichever profile wins the CAS owns the entry, the other returns.
        // This closes the race where MAIN and EXPERIMENTAL both pass a containsKey check at the
        // same millisecond before either reaches the later put() — causing duplicate entries on
        // the same symbol and doubling loss exposure on bad trades.
        String pendingBuyKey = brokerName + ":" + symbol;
        Long existingClaim = riskGate.pendingBuySymbols().putIfAbsent(pendingBuyKey, System.currentTimeMillis());
        if (existingClaim != null) {
            logger.info("{} {} BUY skipped — buy already in flight or claimed by sibling profile ({}s ago)",
                profilePrefix, symbol,
                (System.currentTimeMillis() - existingClaim) / 1000);
            observed("PENDING_BUY");
            return;
        }

        // All code after this point owns the pendingBuyKey claim — ensure it is always released.
        // Without try/finally, early returns (buying power) and throws (Alpaca errors) leave the
        // key stuck for RiskGate.PENDING_BUY_TTL_MS (5 min), silently blocking all buys on this symbol.
        try {

        if (testSimulator == null && client.hasDurableSellSafety()) {
            try {
                var initial = new CycleFunds(null, equity, buyingPower);
                var refreshed = afterExitFunds(initial, profilePrefix);
                if (refreshed == null) {
                    observed("POST_EXIT_UNVERIFIED");
                    return;
                }
                if (refreshed != initial) {
                    equity = refreshed.equity();
                    buyingPower = refreshed.buyingPower();
                    if (portfolioRiskManager.shouldHaltTrading(equity) || riskManager.shouldHaltTrading(equity)) {
                        observed("FINAL_RISK");
                        return;
                    }
                }
            } catch (RuntimeException unavailable) {
                observed("POST_EXIT_UNVERIFIED");
                return;
            }
        }
        // Every pre-sizing gate (cooldowns, PDT, VIX/regime guards, AI filters, etc.) lives in
        // EntryEvaluator now — see its class Javadoc. Each gate's `return;` became a Blocked
        // result; handle that here at exactly the point the old inline code would have returned.
        var entryResult = entryEvaluator.evaluate(symbol, currentPrice, equity, currentVix, regime,
            scalpOverrides, profilePrefix);
        if (entryResult instanceof EntryEvaluator.Blocked blocked) {
            logger.info("{} {}: entry blocked by EntryEvaluator: {}", profilePrefix, symbol, blocked.reason());
            observed(blocked.category().code());
            return;
        }

        // Full sizing pipeline (Kelly base → bear-streak penalty → Phase 3 adaptive → buying-power
        // cap → AI anomaly/risk gates → ATR stop/TP → ATR vol-targeted sizing → hard notional cap
        // → afternoon haircut) lives in PositionSizer now — see its class Javadoc. The two AI gates
        // that used to `return;` straight out of this method now surface as PositionSizer.Halt;
        // handle that here at exactly the point the old inline code would have returned.
        var sizing = positionSizer.evaluate(symbol, currentPrice, equity, buyingPower, currentVix,
            regime, scalpOverrides, profilePrefix);
        if (sizing instanceof PositionSizer.Halt halt) {
            logger.info("{} {}: entry halted by PositionSizer: {}", profilePrefix, symbol, halt.reason());
            observed("SIZING");
            return;
        }
        var sized = (PositionSizer.Sized) sizing;
        double riskSizedShares = sized.quantity();
        double positionSize = riskSizedShares;
        double stopLoss = sized.stopLoss();
        double takeProfit = sized.takeProfit();
        if (model!=null) {
            // Keep tighter risk/ATR limits. Never increase approved shares or widen the stop.
            stopLoss=Math.max(stopLoss,currentPrice*.99);
            takeProfit=EtfEconomics.target(model,currentPrice,takeProfit);
        }

        // P0 safety: Alpaca's fractional entry is a simple order without native
        // bracket protection. The legacy path tried a native stop before the BUY
        // had filled, potentially leaving a filled position unprotected. Until
        // fill-driven fractional stop placement is implemented and verified,
        // reject fractional live entries instead of trading without broker stops.
        if (testSimulator == null && isFractionalQuantity(positionSize)) {
            double wholeShares = wholeShareQuantity(positionSize);
            if (wholeShares >= 1.0) {
                logger.info("{} {}: reducing sized quantity {} to {} whole shares for broker brackets",
                    profilePrefix, symbol, positionSize, wholeShares);
                positionSize = wholeShares;
            }
        }
        if (testSimulator == null && isFractionalQuantity(positionSize)) {
            logger.warn("{} {}: FRACTIONAL LIVE BUY BLOCKED (qty={}). Broker-confirmed protective-stop workflow not implemented.",
                profilePrefix, symbol, positionSize);
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] FRACTIONAL BUY BLOCKED: %s. Safety requires confirmed fill and broker stop.",
                    profile.name(), symbol), "WARN");
            if (fractionalAt == null) fractionalAt = new HashMap<>();
            fractionalAt.put(symbol, Instant.now());
            observed("FRACTIONAL");
            if (sized.limit() != null && sized.limit() != PositionSizer.Limit.NONE)
                observed("SIZE_" + sized.limit().name());
            return;
        }

        if (realized) {
            // Retain the original approved stop-risk budget for final wire-price rounding.
            // Only shrink the requested quantity. Never promote a fraction to a share.
            positionSize = EntryRegimePolicy.conservativeShares(positionSize);
            if (positionSize == 0) {
                observed("FRACTIONAL");
                return;
            }
        }
        if (fractionalAt != null) fractionalAt.remove(symbol);
        TradePosition newPosition = new TradePosition(
            symbol,
            currentPrice,
            positionSize,
            stopLoss,
            takeProfit,
            java.time.Instant.now()
        );

        logger.info("{} {}: BUY sized: ReferencePrice=${}, StopLoss=${}, TakeProfit={}",
            profilePrefix, symbol, currentPrice, stopLoss, takeProfit);
        
        // Used only after exact broker fill confirmation.
        String submittedClientOrderId = null;
        double verifiedFillPrice = currentPrice;

        if (!acceptLiveBar(symbol, referenceBar, "sized")) return;

        // Admission spans caller-owned durable claim through final lot write.
        try (var scope = testSimulator == null ? client.beginMutationScope() : null) {

        // Place order (skip if in test mode)
        if (testSimulator == null) {
            // Calculate order value
            double orderValue = positionSize * currentPrice;
            
            // Check minimum order amount ($10.00).
            // Below $10 the position is too small to meaningfully capture P&L and
            // creates noise (e.g. $6 GLD fractional shares on a $1K Alpaca account).
            if (orderValue < 10.00) {
                logger.warn("{} {}: ⚠️ Order value ${} is below minimum $10.00 - SKIPPING",
                    profilePrefix, symbol, String.format("%.2f", orderValue));

                // Broadcast to UI with capital increase recommendation
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⚠️ SKIPPED: %s order ($%.2f < $10.00 minimum) - " +
                        "💡 Recommendation: Increase capital for better position sizing",
                        profile.name(), symbol, orderValue),
                    "WARN"
                );
                
                // Don't track position since order wasn't placed
                observed("MIN_NOTIONAL");
                return;
            }
            
            // Determine optimal order type (limit vs market) based on conditions
            var orderCtx = new OrderContext(
                symbol, "buy", currentPrice, equity, currentVix, regime,
                profile.strategyType(), false, false, false, positionSize
            );
            var orderDecision = orderTypeSelector.selectOrderType(orderCtx);
            Double entryLimitPrice = orderDecision.limitPrice();
            if (model!=null && !EtfEconomics.targetCoversCosts(currentPrice,entryLimitPrice,
                    takeProfit,economicCost(symbol))) {
                observed("ETF24_TARGET_COST");
                return;
            }

            // Refresh actual affordability after sizing and after choosing the entry price.
            // Never raise the proposed quantity or rely on the possibly stale cycle BUYING_POWER.
            // This runs only on a genuine live Alpaca candidate, before a durable intent is claimed.
            if ("alpaca".equalsIgnoreCase(brokerName)) {
                double affordable = refreshFinalBuyQuantity(positionSize, riskSizedShares, currentPrice,
                    entryLimitPrice, stopLoss, takeProfit, equity);
                if (!Double.isFinite(affordable)) {
                    observed("FINAL_FUNDS_UNAVAILABLE");
                    return;
                }
                if (affordable <= 0.0 || affordable * currentPrice < 10.0) {
                    observed("FINAL_AFFORDABILITY");
                    return;
                }
                if (affordable < positionSize) {
                    logger.info("{} {}: reducing order to current cash/buying-power budget", profilePrefix, symbol);
                    positionSize = affordable;
                }
            }

            if (com.trading.bot.TradingBot.isTradingPaused()) {
                observed("PAUSED");
                return;
            }
            if (!entryRegimeStillValid(regime, currentVix) || com.trading.bot.TradingBot.isTradingPaused()) return;
            if (!validEtfEvidence(symbol,regime,model,etfEvidence,Instant.now())) {
                observed("ETF24_STALE");
                return;
            }
            // Diagnostic values use the bracket's wire precision. Do not change quantity or levels.
            observeExpectancy(symbol,regime,currentPrice,entryLimitPrice,positionSize,stopLoss,takeProfit);
            // Durable intent must be committed BEFORE the network request. On timeout
            // retain this exact identifier and require broker reconciliation.
            String clientOrderId = "atp_" + java.util.UUID.randomUUID().toString().replace("-", "");
            if (!claimFinalBuyIntent(symbol, clientOrderId, positionSize, stopLoss, takeProfit,
                    model == null ? null : model.band())) {
                logger.warn("{} {}: final risk or durable intent gate refused BUY",
                    profilePrefix, symbol);
                observed("FINAL_RISK");
                return;
            }
            if (!entryRegimeStillValid(regime, currentVix) || com.trading.bot.TradingBot.isTradingPaused()) {
                database.releaseBrokerEntryIntent(brokerName, symbol, clientOrderId);
                return;
            }
            if (!validateUnsubmittedBuy(symbol, clientOrderId, referenceBar)) return;
            // The scan and sizing/admission work may have crossed the entry cutoff.
            // Only this never-submitted intent is released; ambiguous submissions remain durable.
            if (client.hasDurableSellSafety() && config.isEodExitEnabled() && !isGoodEntryTime()) {
                database.releaseBrokerEntryIntent(brokerName, symbol, clientOrderId);
                observed("EOD_ENTRY_WINDOW");
                return;
            }
            logger.info("{} {} BUY intent prepared client_order_id={}", profilePrefix, symbol, clientOrderId);
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] 🔄 Preparing BUY %s: %.3f shares @ $%.2f (Estimated cost: $%.2f)",
                    profile.name(), symbol, positionSize, currentPrice, positionSize * currentPrice),
                "INFO"
            );
            boolean durableSubmission = client.hasDurableSellSafety();
            // ETF validity is shorter than minute-bar validity. Do not send if it
            // expired while claiming SQLite intent, refreshing regime or emitting diagnostics.
            if (!validateUnsubmittedEtf(symbol,clientOrderId,regime,model,etfEvidence,Instant.now())) return;
            submittedClientOrderId = clientOrderId;
            attempts++;
            // Partial fills, timeouts and failed journal writes must not admit a second
            // BUY before the next reconciliation. An acknowledgement is not a fill.
            unverifiedSubmission = durableSubmission;
            com.trading.api.model.BracketOrderResult bracketResult;
            try {
                bracketResult = model == null
                        ? client.placeBracketOrderTracked(symbol, positionSize, "buy",
                            takeProfit, stopLoss, null, entryLimitPrice, clientOrderId)
                        : client.placeBracketOrderTracked(symbol, positionSize, "buy",
                            takeProfit, stopLoss, null, entryLimitPrice, clientOrderId,
                            () -> validEtfEvidence(symbol, regime, model, etfEvidence, Instant.now()));
            } catch (ResilientBrokerClient.MutationDeadlineElapsed unsent) {
                if (model == null || !unsent.isEtfEvidenceExpired()) throw unsent;
                // The decorated supplier expressly vetoed this exact invocation before
                // calling the delegate. An ordinary timeout remains ambiguous.
                attempts--;
                unverifiedSubmission = false;
                database.releaseBrokerEntryIntent(brokerName, symbol, clientOrderId);
                observed("ETF24_STALE");
                return;
            }

            if (bracketSubmissionUnconfirmed(bracketResult)) {
                // An API timeout/error does not prove the broker rejected this order.
                // A market-order fallback could buy twice and bypass server-side stops.
                // Do not mutate the internal portfolio: reconcile broker orders/fills first.
                String failureReason = bracketResult == null ? "null bracket response" : bracketResult.message();
                logger.error("{} {}: BRACKET SUBMISSION UNCONFIRMED ({}). No fallback BUY; broker reconciliation required before any new entry.",
                    profilePrefix, symbol, failureReason);
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] 🚨 BRACKET ORDER UNCONFIRMED: %s. No fallback order sent; verify broker orders and fills.",
                        profile.name(), symbol),
                    "ERROR");
                return;
            }
            database.updateBrokerEntryIntent(brokerName, symbol, clientOrderId, "ACKNOWLEDGED");
            if (bracketResult.needsClientSideMonitoring()) {
                // Order succeeded but fractional — Alpaca doesn't support bracket orders for fractions.
                // Place a separate native GTC stop-market order to provide crash-safe protection.
                // This order persists on Alpaca even if the bot restarts.
                logger.warn("{} {}: ⚠️ Fractional position — placing native GTC stop-loss at ${}",
                    profilePrefix, symbol, String.format("%.2f", stopLoss));
                try {
                    client.placeNativeStopOrder(symbol, positionSize, stopLoss);
                    logger.info("{} {}: ✅ Native GTC stop-loss placed at ${} (crash-safe)",
                        profilePrefix, symbol, String.format("%.2f", stopLoss));
                } catch (Exception stopEx) {
                    // Loud signal — fractional position with no broker-side stop is the META-incident
                    // failure mode (only client-side polling stands between this position and unbounded loss).
                    logger.error("{} {}: 🚨 NATIVE STOP FAILED on fractional position ({}). Position is protected ONLY by client-side polling — restart or outage = unbounded loss exposure.",
                        profilePrefix, symbol, stopEx.getMessage());
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] 🚨 BROKER STOP FAILED: %s (fractional) — only client-side stop active. Investigate immediately.",
                            profile.name(), symbol),
                        "ERROR");
                }

                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⚠️ BUY FILLED (Fractional): %s %.3f shares @ $%.2f — GTC stop @ $%.2f",
                        profile.name(), symbol, positionSize, currentPrice, stopLoss),
                    "WARN"
                );
            } else {
                // Alpaca activates bracket legs after the entry fills. Verify the fill separately.
                logger.info("{} {}: broker acknowledged bracket; fill and active legs require verification",
                    profilePrefix, symbol);

                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] BUY ORDER ACCEPTED (fill pending verification): %s %.3f shares @ $%.2f (Bracket submitted)",
                        profile.name(), symbol, positionSize, currentPrice),
                    "SUCCESS"
                );
            }
        }

        List<Position> confirmedInventory = null;
        // Broker order acceptance is not a fill. A pending or partially-filled
        // order must not be recorded internally as a fully filled position.
        // The regular reconciliation cycle will recover fills from broker truth.
        if (testSimulator == null) {
            try {
                var order = client.getOrderByClientOrderId(submittedClientOrderId);
                if (order == null || !"filled".equals(order.path("status").asText(""))) {
                    logger.warn("{} {}: BUY broker_status={} awaiting reconciliation", profilePrefix, symbol,
                        order == null ? "unknown" : order.path("status").asText("unknown"));
                    return;
                }
                double orderFillPrice = verifiedBuyFillPrice(order, submittedClientOrderId, symbol, positionSize);
                if (!Double.isFinite(orderFillPrice)) {
                    logger.warn("{} {}: broker BUY fill identity/quantities/price not verified; deferring", profilePrefix, symbol);
                    return;
                }
                verifiedFillPrice = orderFillPrice;
                var filledPositions = client.getPositions();
                confirmedInventory = filledPositions;
                if (filledPositions == null) {
                    logger.error("{} {}: broker positions unavailable after order submission; delaying local recording",
                        profilePrefix, symbol);
                    return;
                }
                if (!confirmsWholeBuyPosition(filledPositions, symbol, positionSize)) {
                    logger.warn("{} {}: order accepted but full position not confirmed at broker; delaying local recording until reconciliation",
                        profilePrefix, symbol);
                    return;
                }
            } catch (Exception e) {
                logger.error("{} {}: could not confirm broker fill; delaying local recording", profilePrefix, symbol, e);
                return;
            }
            newPosition = new TradePosition(symbol, verifiedFillPrice, positionSize,
                stopLoss, takeProfit, java.time.Instant.now());
        }

        // Update portfolio and cross-profile tracker atomically
        portfolio.setPosition(symbol, Optional.of(newPosition));
        riskGate.globalHeldSymbols().put(symbol, profilePrefix);
        if (scalpOverrides != null) {
            riskGate.scalpHeldSymbols().add(symbol);
        }
        riskGate.setLastEntryEpochMs(System.currentTimeMillis()); // arm entry stagger for next 90s

        // Record trade with full market context for adaptive learning (regime, VIX, breadth).
        // Re-read breadth here rather than threading it out of EntryEvaluator's market-breadth
        // gate: marketBreadthAnalyzer caches internally, so this is a cheap re-read, not a
        // second computation, and keeps EntryEvaluator's Result free of this method's own concerns.
        String entryStrategyTag = scalpOverrides != null ? "SCALP" : profile.strategyType();
        database.recordTradeWithContext(
            symbol,
            entryStrategyTag,
            profile.name(),
            brokerName,
            newPosition.entryTime(),
            verifiedFillPrice,
            positionSize,
            stopLoss,
            takeProfit,
            regime != null ? regime.name() : "UNKNOWN",
            currentVix,
            marketBreadthAnalyzer.getCurrentBreadth(), submittedClientOrderId
        );
        if (testSimulator == null && client.hasDurableSellSafety()) {
            // Keep verified fills even if the broker legs have not activated yet.
            auditInventory = confirmedInventory;
            noteCoverage(inspectLocalStops(confirmedInventory));
            unverifiedSubmission = false;
        }
        // Stamp entry_reason: strategy tag + VIX + regime so post-analysis can filter by conditions.
        // The `strategy` column carries only profile.strategyType() ("MACD") for every non-scalp
        // entry, so it cannot tell a Momentum/MTF/ORB/MeanReversion entry from a MACD one — the
        // 2026-09-21 review found earlier "Momentum never fires / 100% MACD" conclusions were an
        // artifact of exactly that. entry_reason records the real signal source instead.
        String signalSource = scalpOverrides != null ? "SCALP" : strategyManager.getActiveStrategy();
        String entryReason = String.format("%s | %s | regime=%s vix=%.1f sl=%.2f tp=%.2f",
            entryStrategyTag, signalSource, regime != null ? regime.name() : "UNKNOWN", currentVix, stopLoss, takeProfit);
        if (model!=null) entryReason += " etf24=" + model.band().name();
        database.setEntryReason(symbol, brokerName, entryReason);
        logger.info("[TRADE_OPEN] {} {} qty={} entry=${} sl=${} tp=${} reason={}",
            profile.name(), symbol, String.format("%.3f", positionSize),
            String.format("%.2f", verifiedFillPrice), String.format("%.2f", stopLoss),
            String.format("%.2f", takeProfit), entryStrategyTag);
        // Broadcast trade event
        TradingWebSocketHandler.broadcastTradeEvent(
            symbol, "BUY", verifiedFillPrice, positionSize,
            profile.name() + " Profile"
        );

        } // Release mutation scope after final caller-owned local acknowledgement.

        } finally {
            if (unverifiedSubmission) noteCoverage(StopCheck.UNKNOWN);
            // Always release the in-flight lock — covers success, early returns, and thrown exceptions.
            riskGate.pendingBuySymbols().remove(pendingBuyKey);
        }
    }

    private void broadcastProfileUpdate(double equity) {
        var totalPnL = equity - capital;
        var pnlPercent = (totalPnL / capital) * 100;
        
        // Note: This broadcasts to all clients, but includes profile name in message
        // Dashboard can filter/aggregate by profile
        TradingWebSocketHandler.broadcastActivity(
            String.format("[%s] Portfolio: $%.2f | P&L: $%.2f (%.2f%%) | Positions: %d",
                profile.name(), equity, totalPnL, pnlPercent, 
                portfolio.getActivePositionCount()),
            "INFO"
        );
    }

    /**
     * Remove expired entries from riskGate.stopLossCooldowns() map to prevent memory leak.
     * Called at the start of each trading cycle.
     */
    private void cleanupExpiredCooldowns() {
        long now = System.currentTimeMillis();
        riskGate.stopLossCooldowns().entrySet().removeIf(entry -> entry.getValue() < now);
        riskGate.pendingBuySymbols().entrySet().removeIf(entry -> now - entry.getValue() > RiskGate.PENDING_BUY_TTL_MS);
    }

    /**
     * Reconcile internal portfolio state with actual Alpaca positions.
     * Removes any internal positions that no longer exist on Alpaca.
     * This prevents stale state from blocking new entries after external sells,
     * stop-loss fills, or other exit paths that may miss portfolio cleanup.
     */
    private final java.util.Set<String> reportedNonLongPositions = new java.util.HashSet<>();

    /**
     * Never treat a case-mismatched symbol as broker-flat. Validate the snapshot
     * before any reconciliation writes, recovery records, or tracking cleanup.
     */
    private static boolean mergeReconciliationSymbol(java.util.Map<String,String> identities, String symbol) {
        if (symbol == null || symbol.isBlank() || !symbol.equals(symbol.strip())) return false;
        String other = identities.putIfAbsent(symbol.toUpperCase(java.util.Locale.ROOT), symbol);
        return other == null || symbol.equals(other);
    }

    private boolean reconcilePortfolioWithBroker(String profilePrefix) {
        try {
            var brokerPositions = client.getPositions();
            reconciledInventory = brokerPositions;
            boolean durable = client.hasDurableSellSafety();
            var lots = durable ? database.openReconciliationLots(brokerName)
                    : java.util.List.<TradeDatabase.ReconciliationLot>of();
            if (durable) {
                if (brokerPositions == null || lots == null) return false;
                var identities = new java.util.HashMap<String,String>();
                var inventorySymbols = new java.util.HashSet<String>();
                var localLotSymbols = new java.util.HashSet<String>();
                for (var position : brokerPositions) {
                    if (!mergeReconciliationSymbol(identities, position.symbol())
                            || !inventorySymbols.add(position.symbol())) {
                        logger.error("{} Ambiguous broker position identity; reconciliation deferred", profilePrefix);
                        return false;
                    }
                }
                for (var lot : lots) {
                    if (!mergeReconciliationSymbol(identities, lot.symbol())
                            || !localLotSymbols.add(lot.symbol())) {
                        logger.error("{} Ambiguous local lot identity; reconciliation deferred", profilePrefix);
                        return false;
                    }
                }
                for (String symbol : portfolio.getActiveStoredSymbols()) {
                    if (!mergeReconciliationSymbol(identities, symbol)) return false;
                }
                for (String pendingKey : riskGate.pendingExitOrders().keySet()) {
                    String[] parts = pendingKey.split(":", 2);
                    if (parts.length == 2 && brokerName.equals(parts[0])
                            && !mergeReconciliationSymbol(identities, parts[1])) return false;
                }
                for (var exit : riskGate.urgentExitQueue().values()) {
                    if (brokerName.equals(exit.broker()) && !mergeReconciliationSymbol(identities, exit.symbol())) {
                        return false;
                    }
                }
            }
            var brokerSymbols = new java.util.HashSet<String>();
            var unresolved = new java.util.HashSet<String>();
            var refreshedEntries = new java.util.HashSet<String>();
            for (var pos : brokerPositions) {
                brokerSymbols.add(pos.symbol());
                if (!pos.isConfirmedLong()) {
                    unresolved.add(pos.symbol());
                    if (reportedNonLongPositions.add(pos.symbol())) {
                        String message = profilePrefix + " Broker position outside long-only mandate for " + pos.symbol()
                            + ". New entries blocked. Inspect broker executions and surviving orders.";
                        logger.error("{}", message);
                        TradingWebSocketHandler.broadcastActivity(message, "ERROR");
                    }
                }
            }

            reportedNonLongPositions.retainAll(unresolved);
            if (durable) {
                var legacyHistoryCandidates = new java.util.HashSet<Long>();
                for (var lot : lots) {
                    var amendment = database.getExitAmendment(lot.id());
                    if (brokerSymbols.contains(lot.symbol())) {
                        var held = brokerPositions.stream()
                            .filter(position -> lot.symbol().equals(position.symbol())).toList();
                        if (lot.entryFillPending()) {
                            // A growing position may be the original partial BUY, but only
                            // exact broker fill identity and atomic lot CAS can advance it.
                            var intent = database.getBrokerEntryIntent(brokerName,lot.symbol());
                            if (held.size()!=1 || amendment!=null || intent==null
                                    || !intent.clientOrderId().equals(lot.entryClientId())) {
                                unresolved.add(lot.symbol());
                            } else {
                                reconcileOwnedEntry(intent,lot,held.getFirst(),refreshedEntries,unresolved);
                            }
                            continue;
                        }
                        if (held.size() != 1 || !held.getFirst().isConfirmedLong()
                                || !Double.isFinite(lot.quantity()) || lot.quantity() <= 0
                                || held.getFirst().quantity() > lot.quantity()) {
                            // A larger holding is not the original lot, even if the
                            // symbol is identical; never report a reconciled identity.
                            unresolved.add(lot.symbol());
                        } else if (!FlatExitReconciliation.observedTargetConsistentWithRemaining(
                                lot, held.getFirst().quantity())) {
                            // A cumulative native fill cannot be reversed by an
                            // apparently larger holding. Do not treat a new lot,
                            // contradictory inventory or malformed checkpoint as safe.
                            unresolved.add(lot.symbol());
                        } else if (amendment != null) {
                            // A durable replacement is not a fill. Until the exact amended
                            // chain is reconciled, hold new entries and never fall back to
                            // the original bracket or an unlinked history match.
                            unresolved.add(lot.symbol());
                            if (held.getFirst().quantity() < lot.quantity()) {
                                var partial = FlatExitReconciliation.amendedPartialTakeProfit(
                                        client, lot, held.getFirst().quantity(), amendment);
                                if (partial.isPresent()) {
                                    var evidence = partial.get();
                                    // Preserve cumulative fill evidence even if the residual
                                    // stop remains unverified; the unresolved flag stays set.
                                    database.checkpointAmendedPartialTakeProfit(brokerName, lot, amendment,
                                            evidence.orderId(), evidence.quantity(), evidence.averagePrice());
                                }
                            }
                        } else if (lot.entryClientId() != null && lot.exitClientId() == null && lot.alreadySold() == 0
                                && held.getFirst().quantity() < lot.quantity()) {
                            var partial = FlatExitReconciliation.partialTakeProfit(client, lot, held.getFirst().quantity());
                            if (partial.isEmpty() || !database.checkpointPartialTakeProfit(brokerName, lot,
                                    partial.get().orderId(), partial.get().quantity(), partial.get().averagePrice())
                                    || !partial.get().stopConfirmed()) {
                                unresolved.add(lot.symbol());
                            }
                        }
                        continue;
                    }
                    unresolved.add(lot.symbol());
                    var open = client.getOpenOrders(lot.symbol());
                    if (open == null || !open.isArray() || !open.isEmpty()) continue;
                    var legacyIntent = amendment == null && lot.entryClientId() == null && lot.exitClientId() == null
                            ? database.getBrokerEntryIntent(brokerName, lot.symbol()) : null;
                    // Only genuinely unlinked, broker-flat lots may use history. Rejected
                    // bracket/amendment evidence must never downgrade to quantity matching.
                    if (amendment == null && legacyIntent == null && lot.entryClientId() == null
                            && lot.exitClientId() == null && lot.alreadySold() == 0 && lot.observedTargetId() == null
                            && lot.observedTargetQty() == 0 && lot.observedTargetPrice() == 0
                            && database.getBrokerExitIntent(brokerName, lot.symbol()) == null) {
                        legacyHistoryCandidates.add(lot.id());
                    }
                    var fill = amendment != null
                            ? FlatExitReconciliation.amendedFill(client, lot, Instant.now(), amendment)
                            : legacyIntent != null
                                ? FlatExitReconciliation.legacyBracketFill(client, lot, Instant.now(), legacyIntent)
                                : FlatExitReconciliation.linkedFill(client, lot, Instant.now());
                    if (fill.isEmpty()) continue;
                    var execution = fill.get();
                    boolean closed = amendment != null
                            ? database.closeReconciledAmendedLot(brokerName, lot, amendment, execution.time(), execution.price())
                            : legacyIntent == null
                                ? database.closeReconciledLot(brokerName, lot, execution.time(), execution.price())
                            : database.closeReconciledLot(brokerName, lot, execution.time(), execution.price(),
                                    legacyIntent.clientOrderId());
                    if (!closed) continue;
                    unresolved.remove(lot.symbol());
                    double pnl = (execution.price() - lot.price()) * lot.quantity();
                    exitEvaluator.applyPostExitCooldown(lot.symbol(), execution.price(), pnl, profilePrefix, "reconciliation");
                }

                // Recheck the journals immediately before using the migration fallback.
                for (var lot : lots) {
                    if (!legacyHistoryCandidates.contains(lot.id()) || !unresolved.contains(lot.symbol())
                            || database.getBrokerEntryIntent(brokerName, lot.symbol()) != null
                            || database.getBrokerExitIntent(brokerName, lot.symbol()) != null) continue;
                    var open = client.getOpenOrders(lot.symbol());
                    if (open == null || !open.isArray() || !open.isEmpty()) continue;
                    var history = client.getOrderHistory(lot.symbol(), 50);
                    if (history == null || !history.isArray() || history.size() >= 50
                            || !Double.isFinite(lot.quantity())
                            || lot.quantity() <= 0 || lot.entryTime() == null) continue;
                    // History is only a migration fallback. Never trust the request's symbol
                    // filter or pick the first of multiple possible executions.
                    Instant fillTime = null;
                    double fillPrice = 0;
                    boolean ambiguous = false;
                    Instant sampledAt = Instant.now();
                    for (var order : history) {
                        if ("buy".equals(order.path("side").textValue())) continue;
                        try {
                            // Canceled orders can still include executions. Ignore only proven
                            // zero-fill terminal sells or executions strictly before entry.
                            String status = order.path("status").asText("");
                            if (!"sell".equals(order.path("side").textValue())) {
                                ambiguous = true;
                                break;
                            }
                            if (("canceled".equals(status) || "expired".equals(status) || "rejected".equals(status))
                                    && new BigDecimal(order.path("filled_qty").asText()).signum() == 0) continue;
                            Instant time = Instant.parse(order.path("filled_at").asText());
                            if (time.isBefore(lot.entryTime())) continue;
                            var expected = BigDecimal.valueOf(lot.quantity());
                            double price = new BigDecimal(order.path("filled_avg_price").asText()).doubleValue();
                            if (!"filled".equals(status) || fillTime != null || time.isAfter(sampledAt)
                                    || !lot.symbol().equals(order.path("symbol").textValue())
                                    || !Double.isFinite(price) || price <= 0
                                    || expected.compareTo(new BigDecimal(order.path("filled_qty").asText())) != 0
                                    || (order.has("qty") && expected.compareTo(new BigDecimal(order.path("qty").asText())) != 0)) {
                                ambiguous = true;
                                break;
                            }
                            fillTime = time;
                            fillPrice = price;
                        } catch (java.time.DateTimeException | NumberFormatException invalid) {
                            ambiguous = true;
                            break;
                        }
                    }
                    if (ambiguous || fillTime == null
                            || !database.closeReconciledLot(brokerName, lot, fillTime, fillPrice)) continue;
                    unresolved.remove(lot.symbol());
                    double pnl = (fillPrice - lot.price()) * lot.quantity();
                    exitEvaluator.applyPostExitCooldown(lot.symbol(), fillPrice, pnl, profilePrefix, "reconciliation");
                }
            }
            var internalSymbols = portfolio.getActiveStoredSymbols();
            int removed = 0;
            for (String symbol : internalSymbols) {
                if (!brokerSymbols.contains(symbol)) {
                    // Arm the re-entry cooldown BEFORE clearing the position.
                    // Broker-side native stop/TP fills bypass handleSell() and handleTakeProfit(),
                    // so the cooldown would never be set — allowing immediate re-entry on the next
                    // cycle. This is the root cause of rapid same-symbol re-entries (e.g. NVDA
                    // entered twice within 9 minutes on July 6, 2026).
                    riskGate.stopLossCooldowns().put(symbol, System.currentTimeMillis() + config.getStopLossCooldownMs());
                    // Cancel any native stop/trailing-stop orders that survived the broker-side fill.
                    // Without this, a native stop placed by updateTrailingStop() can trigger on a flat
                    // account and create an accidental short position.
                    if (durable) {
                        if (unresolved.contains(symbol)) continue;
                        var open = client.getOpenOrders(symbol);
                        if (open == null || !open.isArray() || !open.isEmpty()) {
                            unresolved.add(symbol);
                            continue;
                        }
                    } else {
                        exitEvaluator.cancelExistingOrders(profilePrefix, symbol);
                    }
                    portfolio.setPosition(symbol, Optional.empty());
                    exitEvaluator.clearPositionTracking(symbol);
                    removed++;
                    logger.info("{} Reconciliation: removed stale position {} (not found at broker) — {}-min re-entry cooldown armed",
                        profilePrefix, symbol, config.getStopLossCooldownMs() / 60000);
                }
            }
            if (removed > 0) {
                logger.warn("{} Reconciliation: removed {} stale position(s), active count now {}",
                    profilePrefix, removed, portfolio.getActivePositionCount());
            }

            // Clean up pending exit orders for positions that have been filled (no longer at broker).
            // Use a snapshot of keys to avoid concurrent-modification issues with ConcurrentHashMap.
            // Also clear STALE entries: order placed >20 min ago but position still exists at broker
            // (this happens when orders expire after market close or are rejected by the broker).
            long staleThresholdMs = 20 * 60 * 1000L; // 20 minutes
            long now = System.currentTimeMillis();
            int clearedExits = 0;
            for (String pendingKey : new java.util.HashSet<>(riskGate.pendingExitOrders().keySet())) {
                // Key format is "brokerName:symbol" — extract symbol for broker-position lookup
                String[] parts = pendingKey.split(":", 2);
                if (parts.length < 2 || !brokerName.equals(parts[0])) continue;
                String symbol = parts[1];
                if (unresolved.contains(symbol)) continue;
                if (!brokerSymbols.contains(symbol)) {
                    riskGate.pendingExitOrders().remove(pendingKey);
                    clearedExits++;
                    logger.info("{} Pending exit cleared: {} (position filled/gone from broker)",
                        profilePrefix, symbol);
                } else {
                    // Position still exists — check if our "pending" order is stale
                    long placedAt = riskGate.pendingExitOrders().getOrDefault(pendingKey, now);
                    if (now - placedAt > staleThresholdMs) {
                        riskGate.pendingExitOrders().remove(pendingKey);
                        clearedExits++;
                        logger.warn("{} Stale pending exit cleared for {} — order is {}min old but position still exists (likely expired/rejected by broker); will re-evaluate next cycle",
                            profilePrefix, symbol, (now - placedAt) / 60000);
                    }
                }
            }

            // Also clear urgent exit queue for THIS broker's entries that are no longer at broker.
            // Filter by exit.broker so multi-broker mode doesn't clear another broker's queue.
            for (String key : new java.util.HashSet<>(riskGate.urgentExitQueue().keySet())) {
                RiskGate.UrgentExit exit = riskGate.urgentExitQueue().get(key);
                if (exit == null || !brokerName.equals(exit.broker())) continue;
                if (!unresolved.contains(exit.symbol()) && !brokerSymbols.contains(exit.symbol())) {
                    riskGate.urgentExitQueue().remove(key);
                    logger.info("{} Urgent exit cleared: {} (position filled/gone from broker)",
                        profilePrefix, exit.symbol());
                }
            }

            // Clean up ghost OPEN DB records for symbols no longer held at this broker.
            // First attempt to recover real fill prices from Alpaca order history so that
            // orphaned rows are closed with actual P&L (not CANCELLED with $0).
            // This fixes the "CANCELLED with pnl=0" problem caused by restarts or broker-side stops.
            try {
                var orderHistory = durable ? null : client.getDelegate().getOrderHistory(null, 50);
                if (orderHistory != null && orderHistory.isArray()) {
                    // Needed to compute pnl (for the post-loss gates below) before closeTrade() marks
                    // the row CLOSED and its entry_price/quantity become historical.
                    var openRecordsBySymbol = new java.util.HashMap<String, TradeDatabase.OpenTradeRecord>();
                    for (var rec : database.getOpenTradeRecords(brokerName)) {
                        openRecordsBySymbol.put(rec.symbol(), rec);
                    }
                    for (var order : orderHistory) {
                        String side = order.path("side").asText("");
                        String status = order.path("status").asText("");
                        String sym = order.path("symbol").asText("");
                        if (!"sell".equals(side) || !"filled".equals(status)) continue;
                        if (brokerSymbols.contains(sym)) continue; // still held
                        if (!database.hasOpenTrade(sym, brokerName)) continue; // no orphan to close
                        double fillPrice = order.path("filled_avg_price").asDouble(0);
                        String filledAtStr = order.path("filled_at").asText("");
                        if (fillPrice <= 0) continue;
                        java.time.Instant fillTime = filledAtStr.isEmpty()
                            ? java.time.Instant.now()
                            : java.time.Instant.parse(filledAtStr);
                        database.closeTrade(sym, fillTime, fillPrice, 0, brokerName, "reconciliation");
                        logger.info("{} Orphan recovery: closed {} with real fill price ${} from order history",
                            profilePrefix, sym, String.format("%.2f", fillPrice));

                        // BUG FIX (2026-09-28): this path — a native stop/TP that filled at the broker
                        // between polling cycles — used to ONLY close the DB row. It never armed the
                        // price-improvement gate, never fed the consecutive-loss counter, and never fed
                        // the circuit breaker, unlike every other exit path (all of which call
                        // ExitEvaluator.applyPostExitCooldown()). Confirmed live: AAPL stopped out via
                        // this exact path at 12:05 ET, and because the gate was never armed, the bot
                        // re-bought AAPL 2h17m later just 0.18% below that exit — the 1% price-improvement
                        // gate would have blocked it — for an avoidable second loss the same day. The flat
                        // re-entry cooldown was already armed a few lines above (by symbol/portfolio, not
                        // by price) — this closes the remaining gap using the fill price now in hand.
                        var openRecord = openRecordsBySymbol.get(sym);
                        if (openRecord != null) {
                            double pnl = (fillPrice - openRecord.entryPrice()) * openRecord.quantity();
                            exitEvaluator.applyPostExitCooldown(sym, fillPrice, pnl, profilePrefix, "reconciliation");
                        }
                    }
                }
            } catch (Exception e) {
                logger.debug("{} Order history fetch for orphan recovery failed: {}", profilePrefix, e.getMessage());
            }
            // P0: never manufacture a CANCELLED/$0 trade merely because the
            // account positions endpoint is flat and history is missing/truncated.
            // A stop fill may have executed at an entirely different price. Keep
            // unresolved DB rows for authoritative Alpaca fill reconciliation.
            for (var openTrade : database.getOpenTradeRecords(brokerName)) {
                if (!brokerSymbols.contains(openTrade.symbol())) {
                    logger.warn("{} UNRESOLVED BROKER EXECUTION: {} has OPEN DB trade but no broker position. "
                        + "Preserving the record until actual fill/cancel evidence is available.",
                        profilePrefix, openTrade.symbol());
                }
            }

            // Ensure every live broker position has a matching OPEN record in the trade DB.
            // This fixes the "0 trades in DB" problem after a redeploy wipes the ephemeral DB:
            // positions that were bought in a previous session are re-inserted as OPEN so that
            // when they are eventually sold, closeTrade() can find them and record P&L.
            // Gate on isMainProfile() — both profiles run reconciliation but only MAIN writes DB
            // recovery records. Without this gate, MAIN and EXPERIMENTAL both call hasOpenTrade()
            // at the same instant (both see false), then both call recordTrade(), creating duplicate
            // OPEN rows whose averaged entry price mis-places stops on restart recovery.
            if (profile.isMainProfile()) for (var pos : brokerPositions) {
                if (!pos.isConfirmedLong()) continue;
                String symbol = pos.symbol();
                // A held lot in this cycle's validated durable snapshot was not
                // closed in the loop above. A later failed hasOpenTrade read
                // must not manufacture a second recovery lot for it.
                if (durable && lots.stream().anyMatch(lot -> symbol.equals(lot.symbol()))) continue;
                if (!database.hasOpenTrade(symbol, brokerName)) {
                    try {
                        var intent = database.getBrokerEntryIntent(brokerName, symbol);
                        if (durable && intent!=null) {
                            // An existing order journal must not be replaced by an
                            // anonymous recovery lot. Keep it pending until exact evidence.
                            reconcileOwnedEntry(intent,null,pos,refreshedEntries,unresolved);
                            continue;
                        }
                        // Never silently relax an intended stop after restart. Broker
                        // already has a position: use original persisted SL/TP when
                        // they are valid, otherwise fall back to conservative defaults
                        // and mark protection as unverified for risk-gating.
                        double restoredStop = intent != null && intent.stopLoss() > 0
                            ? intent.stopLoss()
                            : pos.avgEntryPrice() * (1.0 - profile.stopLossPercent() / 100.0);
                        double restoredTarget = intent != null && intent.takeProfit() > 0
                            ? intent.takeProfit()
                            : pos.avgEntryPrice() * (1.0 + profile.takeProfitPercent() / 100.0);
                        database.recordTrade(
                            symbol,
                            "recovered",
                            profile.name(),
                            brokerName,
                            java.time.Instant.now(),
                            pos.avgEntryPrice(),
                            pos.quantity(),
                            restoredStop,
                            restoredTarget
                        );
                        logger.info("{} DB recovery: inserted OPEN trade for {} (qty={}, entry=${})",
                            profilePrefix, symbol,
                            String.format("%.4f", pos.quantity()),
                            String.format("%.2f", pos.avgEntryPrice()));
                    } catch (Exception e) {
                        if (durable) unresolved.add(symbol);
                        logger.warn("{} DB recovery failed for {}: {}", profilePrefix, symbol, e.getMessage());
                    }
                }
            }
            if (clearedExits > 0) {
                logger.info("{} Cleared {} pending exit order(s) after fill confirmation",
                    profilePrefix, clearedExits);
            }

            // Restore in-memory portfolio from open DB records.
            var openDbTrades = database.getOpenTradeRecords(brokerName);
            int restored = 0;
            for (var trade : openDbTrades) {
                // Never resurrect a pending/phantom DB position unless Alpaca
                // actually reports filled shares. An accepted limit order is not a fill.
                // Verified active partials remain unresolved for entry admission,
                // but their actual holdings must remain visible to protective exits.
                if (!brokerSymbols.contains(trade.symbol()) || (unresolved.contains(trade.symbol())
                        && !refreshedEntries.contains(trade.symbol()))) continue;
                var previous = portfolio.getPosition(trade.symbol());
                if (previous.isEmpty() || refreshedEntries.contains(trade.symbol())) {
                    var position = new com.trading.risk.TradePosition(
                        trade.symbol(), trade.entryPrice(), trade.quantity(),
                        Math.max(trade.stopLoss(),previous.map(TradePosition::stopLoss).orElse(trade.stopLoss())),
                        trade.takeProfit(), trade.entryTime(),
                        Math.max(trade.entryPrice(),previous.map(TradePosition::highestPrice).orElse(trade.entryPrice())),
                        trade.partialExitsExecuted()
                    );
                    portfolio.setPosition(trade.symbol(), java.util.Optional.of(position));
                    restored++;
                    logger.info("{} Memory restore: {} loaded from DB (qty={}, entry=${})",
                        profilePrefix, trade.symbol(),
                        String.format("%.4f", trade.quantity()),
                        String.format("%.2f", trade.entryPrice()));
                }
            }
            if (restored > 0) {
                logger.info("{} Restored {} position(s) from DB into in-memory portfolio", profilePrefix, restored);
            }

            // Sync riskGate.globalHeldSymbols() with every position now tracked in the portfolio.
            // After a restart the static map is empty — without this, the cross-profile
            // ownership guard at handleBuy allows both profiles to buy the same symbol
            // because riskGate.globalHeldSymbols().get(symbol) returns null for all held symbols.
            int synced = 0;
            for (var trade : openDbTrades) {
                if (portfolio.getPosition(trade.symbol()).isPresent()) {
                    riskGate.globalHeldSymbols().putIfAbsent(trade.symbol(), profilePrefix);
                    synced++;
                }
            }
            if (synced > 0) {
                logger.info("{} riskGate.globalHeldSymbols() synced: {} symbol(s) registered as held", profilePrefix, synced);
            }
            reportedRecoveryRiskConflicts.retainAll(brokerSymbols);
            return unresolved.isEmpty();
        } catch (Exception e) {
            logger.warn("{} Reconciliation incomplete; holding new entries", profilePrefix, e);
            return !client.hasDurableSellSafety();
        }
    }

    /**
     * Broadcast order data, including new orders, fills, and cancellations.
     */
    private void broadcastOrderData(String symbol, double quantity, String side, String type, String status, Double price) {
        TradingWebSocketHandler.broadcastOrderUpdate(
            profile.name(), symbol, quantity, side, type, status, price
        );
    }
    
    private void broadcastAccountData(double profileEquity) {
        try {
            // Fetch TOTAL account data from Alpaca
            double totalEquity = profileEquity;
            double lastEquity = profileEquity; // Previous day's equity
            double buyingPower = 0.0;
            double cash = 0.0;
            
            try {
                var account = client.getAccount();
                totalEquity = account.get("equity").asDouble();
                lastEquity = account.has("last_equity") ? account.get("last_equity").asDouble() : totalEquity;
                buyingPower = account.get("buying_power").asDouble();
                cash = account.get("cash").asDouble();
            } catch (Exception e) {
                logger.debug("[{}] Failed to fetch account data, using profile equity", profile.name(), e);
            }
            
            // Calculate capital allocation
            double capitalReserve = totalEquity * config.getSmartCapitalReservePercent();
            double deployableCapital = totalEquity - capitalReserve;
            
            // Get profit targets from config
            double mainTakeProfit = config.getMainTakeProfitPercent();
            double expTakeProfit = config.getExperimentalTakeProfitPercent();
            double stopLoss = profile.stopLossPercent();
            
            TradingWebSocketHandler.broadcastAccountData(
                totalEquity,
                lastEquity,
                buyingPower,
                cash,
                capitalReserve,
                deployableCapital,
                mainTakeProfit,
                expTakeProfit,
                stopLoss
            );
        } catch (Exception e) {
            logger.debug("[{}] Failed to broadcast account data", profile.name(), e);
        }
    }
    
    public void stop() {
        running = false;
        activeInstanceCount.decrementAndGet();
        logger.info("[{}] Stop requested", profile.name());
    }
    
    public TradingProfile getProfile() {
        return profile;
    }
    
    public PortfolioManager getPortfolio() {
        return portfolio;
    }
    
    public int getActivePositionCount() {
        return portfolio.getActivePositionCount();
    }
    
    /**
     * Check if current time is good for entering new positions.
     * Avoids first 15 minutes (9:30-9:45 AM) and optionally last 30 minutes.
     */
    private boolean isGoodEntryTime() {
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"));
        var currentTime = now.toLocalTime();

        // EOD entry block is independent of all other timing flags.
        // Must be checked first: new entries opened at/after EOD exit time would be
        // immediately closed by the EOD exit, creating churn and potential overnight holds.
        // isAvoidFirst15Minutes defaults false, so this was dead code before — fixed.
        if (config.isEodExitEnabled()) {
            if (client != null && client.hasDurableSellSafety()) {
                // Re-check live timing for each entry. A slow scan must not continue to
                // admit BUYs after the actual early/regular close or EOD entry cutoff.
                var calendar = calendarForEod(now.toInstant());
                if (calendar == null || calendar.isEmpty()) return false;
                var session = calendar.get();
                var entryNow = Instant.now();
                if (entryNow.isBefore(session.open())
                        || !entryNow.isBefore(session.deadline()
                                .minus(Duration.ofMinutes(Math.max(0, config.getMainEodEntryCutoffMinutes()))))
                        || !brokerConfirmsEodMarketOpen(session.close())) return false;
            }
            try {
                var eodTime = java.time.LocalTime.parse(config.getEodExitTime());
                var entryDeadline = eodTime.minusMinutes(config.getMainEodEntryCutoffMinutes());
                if (!currentTime.isBefore(entryDeadline)) {
                    logger.debug("Entry blocked — within {}min of EOD exit ({} → cutoff {})",
                        config.getMainEodEntryCutoffMinutes(), config.getEodExitTime(), entryDeadline);
                    return false;
                }
            } catch (Exception e) {
                logger.warn("Could not parse EOD exit time — skipping EOD entry block");
            }
        }

        if (!config.isAvoidFirst15Minutes()) {
            return true; // Open-window feature disabled; EOD block above still applies
        }

        // Avoid first 15 minutes (9:30-9:45 AM)
        var marketOpen = java.time.LocalTime.of(9, 30);
        var safeEntryTime = java.time.LocalTime.of(9, 45);

        if (currentTime.isAfter(marketOpen) && currentTime.isBefore(safeEntryTime)) {
            return false; // Too early
        }

        // Optionally avoid last 30 minutes (legacy, kept for compatibility)
        if (config.isAvoidLast30Minutes()) {
            var marketClose = java.time.LocalTime.of(16, 0);
            var stopEntryTime = java.time.LocalTime.of(15, 30);

            if (currentTime.isAfter(stopEntryTime) && currentTime.isBefore(marketClose)) {
                return false; // Too late
            }
        }

        return true;
    }
    
    /**
     * Update daily P&L tracking and reset at start of new day.
     */
    private void updateDailyPnL(String profilePrefix, double pnl) {
        var today = java.time.LocalDate.now();
        
        if (!today.equals(lastResetDate)) {
            todayPnL = 0.0;
            lastResetDate = today;
            logger.info("{} Daily P&L reset for new trading day", profilePrefix);
        }
        
        todayPnL += pnl;
        logger.debug("{} Daily P&L updated: ${}", profilePrefix, String.format("%.2f", todayPnL));
    }
    
    /**
     * Check if we should reduce risk after hitting daily profit target.
     */
    private boolean shouldReduceRiskAfterTarget(String profilePrefix) {
        if (!config.isDailyProfitTargetEnabled()) {
            return false;
        }
        
        if (todayPnL >= config.getDailyProfitTarget()) {
            if (config.isReduceRiskAfterTarget()) {
                logger.info("{} Daily profit target hit (${}) - reducing risk",
                    profilePrefix, String.format("%.2f", todayPnL));
                return true;
            }
        }
        
        return false;
    }
    
    /**
     * Get position size with daily target adjustment.
     * Reduces size by 50% after hitting daily profit target.
     */
    private double getPositionSizeWithDailyTarget(String profilePrefix, double baseSize) {
        if (shouldReduceRiskAfterTarget(profilePrefix)) {
            return baseSize * 0.5; // Reduce by 50%
        }
        return baseSize;
    }
    
    /**
     * Broadcast bot status for Real-Time Focus Dashboard.
     */
    private void broadcastBotStatusData(boolean isMarketOpen, double currentVix) {
        try {
            // Get current time in ET timezone
            var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"));
            var currentTime = now.toLocalTime();
            
            // Determine market status with extended hours
            String marketStatus;
            if (isMarketOpen) {
                // Check if we're in regular hours (9:30 AM - 4:00 PM)
                var marketOpen = java.time.LocalTime.of(9, 30);
                var marketClose = java.time.LocalTime.of(16, 0);
                
                if (currentTime.isAfter(marketOpen) && currentTime.isBefore(marketClose)) {
                    marketStatus = "OPEN";
                } else {
                    marketStatus = "EXTENDED HOURS";
                }
            } else {
                marketStatus = "CLOSED";
            }
            
            String regime = regimeDetector.getCurrentRegime().regime().toString();
            int posCount = portfolio.getActivePositionCount();
            String nextAction = String.format("Monitoring %d positions for profit targets", posCount);
            String waitingFor = posCount > 0 ? "Positions to reach profit targets" : "Market opportunities";
            
            TradingWebSocketHandler.broadcastBotStatus(
                marketStatus,
                regime,
                currentVix,
                nextAction,
                waitingFor
            );
        } catch (Exception e) {
            logger.debug("[{}] Failed to broadcast bot status", profile.name(), e);
        }
    }
    
    /**
     * Broadcast profit targets monitoring data.
     * Only broadcast from MAIN profile to avoid duplicates.
     */
    private void broadcastProfitTargetsData() {
        // Only broadcast from Main profile to avoid duplicate broadcasts
        if (!profile.isMainProfile()) {
            return;
        }
        
        try {
            var positions = client.getPositions();
            var targets = new java.util.ArrayList<TradingWebSocketHandler.ProfitTargetStatus>();
            
            logger.info("[{}] broadcastProfitTargetsData: Found {} positions", 
                profile.name(), positions.size());
            
            for (var pos : positions) {
                double entryPrice = pos.avgEntryPrice();
                double currentPrice = Math.abs(pos.marketValue() / pos.quantity());
                double pnlPercent = ((currentPrice - entryPrice) / entryPrice) * 100.0;
                
                double targetPercent = config.getVixScaledTakeProfit(latestVix > 0 ? latestVix : 20.0);
                logger.debug("Position {} using target from config: {}%", pos.symbol(), targetPercent);
                double distancePercent = targetPercent - pnlPercent;
                
                String eta = distancePercent < 0.3 ? "Soon" : "-";
                
                logger.debug("Adding target: {} P&L={}% Target={}%", 
                    pos.symbol(), String.format("%.2f", pnlPercent), String.format("%.2f", targetPercent));
                
                targets.add(new TradingWebSocketHandler.ProfitTargetStatus(
                    pos.symbol(),
                    pnlPercent,
                    targetPercent,
                    distancePercent,
                    eta
                ));
            }
            
            // Always broadcast, even if empty - UI needs to know backend is working
            logger.info("[{}] Broadcasting {} profit targets to UI", profile.name(), targets.size());
            TradingWebSocketHandler.broadcastProfitTargets(targets);
        } catch (Exception e) {
            logger.error("[{}] Failed to broadcast profit targets", profile.name(), e);
        }
    }
    
    /**
     * PHASE 3: Get maximum correlation with existing positions
     * TODO: Implement proper correlation calculation when API available
     */
    private double getMaxCorrelation(String newSymbol) {
        String candidate = newSymbol.toUpperCase(java.util.Locale.ROOT);
        java.util.List<String> held = portfolio.getActiveStoredSymbols().stream()
            .map(value -> value.toUpperCase(java.util.Locale.ROOT))
            .filter(value -> !value.equals(candidate)).distinct().toList();
        if (held.isEmpty()) return 0.0; // No other exposure is genuinely zero pairwise risk.
        java.util.List<String> probe = new java.util.ArrayList<>(held);
        probe.add(candidate);
        var row = correlationCalculator.analyzePortfolio(probe).correlationMatrix().get(candidate);
        if (row == null) throw new IllegalStateException("Correlation exposure coverage unavailable");
        double max = 0;
        for (String symbol : held) {
            Double value = row.get(symbol);
            if (value == null || !Double.isFinite(value)) {
                throw new IllegalStateException("Correlation exposure coverage unavailable");
            }
            max = Math.max(max, Math.abs(value));
        }
        return max;
    }

    /**
     * Returns active cooldowns for the dashboard behavior monitor.
     * Key = symbol, Value = expiry timestamp (epoch ms).
     */
    public java.util.Map<String, Long> getActiveCooldowns() {
        long now = System.currentTimeMillis();
        var result = new java.util.LinkedHashMap<String, Long>();
        riskGate.stopLossCooldowns().forEach((symbol, expiresAt) -> {
            if (expiresAt > now) result.put(symbol, expiresAt);
        });
        return result;
    }

    /**
     * Returns consecutive stop-loss counts per symbol for the dashboard.
     */
    public java.util.Map<String, Integer> getConsecutiveStopLosses() {
        return java.util.Collections.unmodifiableMap(riskGate.consecutiveStopLosses());
    }

    /** PDT state — kept for backward-compat; always 0 since PDT abolished June 4 2026. */
    public long getPdtBlockedUntil() { return riskGate.staticPdtBlockedUntil(); }
    public int getPdtDayTradeCount() { return riskGate.staticDayTradeCount(); }

    /**
     * Restore PostLossCooldownTracker state from bot_state table after a restart.
     * Loads all "cooldown:{symbol}" entries, skips expired ones, seeds the tracker.
     * Also restores riskGate.consecutiveStopLosses() from "consec_sl:{symbol}" entries.
     */
    private void restorePostLossCooldownsFromDb(PostLossCooldownTracker tracker) {
        try {
            var cooldowns = database.loadBotStateWithPrefix("cooldown:");
            long now = System.currentTimeMillis();
            int restored = 0;
            int expired = 0;
            for (var entry : cooldowns.entrySet()) {
                String symbol = entry.getKey().substring("cooldown:".length());
                String[] parts = entry.getValue().split(",");
                if (parts.length < 2) continue;
                long expiryMs = Long.parseLong(parts[0].trim());
                int consecLosses = Integer.parseInt(parts[1].trim());
                if (expiryMs <= now) {
                    database.deleteBotState(entry.getKey());
                    // Keep consec_sl — count resets only on a win, not on cooldown expiry.
                    // Bug: previously deleted consec_sl here, so NVDA re-entered every morning
                    // with count=0, always getting the base 6h cooldown instead of 12h extended.
                    if (consecLosses > 0) {
                        riskGate.consecutiveStopLosses().put(symbol, consecLosses);
                        tracker.restoreLossCount(symbol, consecLosses);
                        logger.info("[{}] Cooldown expired for {} — {} consec losses carried forward (resets on win only)",
                            profile.name(), symbol, consecLosses);
                    } else {
                        database.deleteBotState("consec_sl:" + symbol);
                    }
                    expired++;
                    continue;
                }
                // Restore exact persisted state — no recalculation
                tracker.restoreState(symbol, expiryMs, consecLosses);
                riskGate.consecutiveStopLosses().put(symbol, consecLosses);
                logger.info("[{}] Restored post-loss cooldown for {} — expires in {}h ({} consec losses)",
                    profile.name(), symbol,
                    (expiryMs - now) / (60L * 60 * 1000), consecLosses);
                restored++;
            }
            if (restored > 0 || expired > 0) {
                logger.info("[{}] Post-loss cooldown restore: {} active, {} expired/cleaned",
                    profile.name(), restored, expired);
            }
        } catch (Exception e) {
            logger.warn("[{}] Failed to restore post-loss cooldowns from DB: {}", profile.name(), e.getMessage());
        }
    }

    /** Scalp trades executed today across all profiles — resets at midnight. */
    public int getScalpDailyCount() {
        java.time.LocalDate today = java.time.LocalDate.now();
        if (!today.equals(riskGate.scalpCountDate())) {
            riskGate.staticScalpDailyCount().set(0);
            riskGate.setScalpCountDate(today);
        }
        return riskGate.staticScalpDailyCount().get();
    }

    /** Blocked buy reasons — symbols that failed entry gates (gap-down, price improvement). */
    public java.util.Map<String, String> getBlockedBuys() {
        return java.util.Collections.unmodifiableMap(riskGate.blockedBuys());
    }

    /** Trading halt/gate state snapshots — updated each cycle, for dashboard diagnostics. */
    public boolean isPortfolioStopLossHaltActive() { return riskGate.portfolioStopLossHaltActive(); }
    public boolean isMaxDrawdownHaltActive() { return riskGate.maxDrawdownHaltActive(); }
    public double getLatestVixSnapshot() { return riskGate.latestVixSnapshot(); }
    public String getLatestRegimeSnapshot() { return riskGate.latestRegimeSnapshot(); }
    public String getLatestTargetSymbolsSnapshot() { return riskGate.latestTargetSymbolsSnapshot(); }

    /** Per-symbol post-loss cooldown registry (Tier 1.1). Empty map if disabled / no cooldowns. */
    public java.util.Map<String, Long> getPostLossCooldowns() {
        if (riskGate.postLossCooldown() == null) return java.util.Map.of();
        long now = System.currentTimeMillis();
        var snap = riskGate.postLossCooldown().snapshot();
        var live = new java.util.LinkedHashMap<String, Long>();
        snap.forEach((sym, exp) -> { if (exp > now) live.put(sym, exp); });
        return live;
    }

    /** Per-broker circuit breaker snapshot for dashboard (Tier 3.10). */
    public java.util.Map<String, java.util.Map<String, Object>> getCircuitBreakerSnapshot() {
        var out = new java.util.LinkedHashMap<String, java.util.Map<String, Object>>();
        riskGate.circuitBreakers().forEach((broker, cb) -> {
            var info = new java.util.HashMap<String, Object>();
            info.put("tripped", cb.shouldHaltEntries());
            var reason = cb.tripReason();
            info.put("tripReason", reason == null ? null : reason.name());
            info.put("consecutiveLosses", cb.getConsecutiveLosses());
            info.put("sessionDrawdownPct", cb.getSessionDrawdownPct());
            out.put(broker, info);
        });
        return out;
    }

    /** True iff any broker's circuit breaker is currently tripped. */
    public boolean isAnyCircuitBreakerTripped() {
        return riskGate.circuitBreakers().values().stream().anyMatch(CircuitBreakerState::shouldHaltEntries);
    }

}
