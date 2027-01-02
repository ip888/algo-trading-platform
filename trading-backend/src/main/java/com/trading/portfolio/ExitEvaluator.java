package com.trading.portfolio;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.PDTRejectedException;
import com.trading.api.ResilientBrokerClient;
import com.trading.autonomous.ConfigSelfHealer;
import com.trading.config.Config;
import com.trading.exits.ExitStrategyManager;
import com.trading.exits.Phase2ExitStrategies;
import com.trading.exits.TimeDecayExitManager;
import com.trading.exits.TrailingTargetManager;
import com.trading.exits.AdaptiveExitEngine.Excursion;
import com.trading.execution.SmartOrderTypeSelector;
import com.trading.execution.SmartOrderTypeSelector.OrderContext;
import com.trading.monitoring.PositionProtectionAuditor;
import com.trading.persistence.TradeDatabase;
import com.trading.risk.CircuitBreakerState;
import com.trading.risk.RiskManager;
import com.trading.risk.TradePosition;
import com.trading.strategy.TradingProfile;
import com.trading.testing.TestModeSimulator;
import com.trading.websocket.TradingWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Evaluates and executes every position-exit path for one ProfileManager: risk exits (stops,
 * time decay, pre-earnings, winner-runner, regime flip), take-profit/breakeven checks, signal
 * exits, trailing-stop maintenance, the urgent-retry queue, excess-position cleanup, and the
 * end-of-day flatten.
 *
 * <p>Extracted 2026-08-30 from ProfileManager as the third step of the ProfileManager
 * simplification (after RiskGate, then PositionSizer — see their class Javadocs for the same
 * effort's earlier steps). Unlike PositionSizer, this is a <b>same-shape relocation, not a
 * decision/execution split</b>: the source methods each decide AND execute inline (place the
 * broker order, close the DB trade, update cooldowns/circuit-breakers) with early {@code continue}
 * statements woven through per-position loops. Rebuilding that as a clean "decide, then act"
 * pipeline would mean inventing result types for five-plus different exit reasons and passing
 * back much more mutable state than PositionSizer needed — real redesign risk this stage
 * deliberately avoids. So every method here keeps its original control flow verbatim; only the
 * owning class changed.
 *
 * <p><b>What did NOT move, and why:</b> the max-loss/time-based exit check embedded inside the
 * per-symbol target-scanning loop (the method that also evaluates new entries) stayed on
 * ProfileManager, because it shares local variables ({@code currentPosition}, {@code bar},
 * {@code qty}) with the entry-evaluation code in the same method scope — detaching it would risk
 * subtly changing what the entry path sees. {@code updateDailyPnL} and the {@code todayPnL}/
 * {@code lastResetDate} fields it owns also stayed, because {@code todayPnL} is read directly by
 * the (also-staying) daily-loss and daily-profit-target entry gates; it is passed into this class
 * as a callback instead so both sides keep reading the same single value.
 *
 * <p>{@code pdtBlockedUntil} moved onto {@link RiskGate} (as {@code staticPdtBlockedUntil}, the
 * field already existed there as a dashboard-facing mirror — see RiskGate's Javadoc) so that both
 * this class and the handful of call sites still on ProfileManager read and write the same value;
 * previously ProfileManager kept its own copy and synced it into RiskGate's mirror by hand.
 */
final class ExitEvaluator {

    private static final Logger logger = LoggerFactory.getLogger(ExitEvaluator.class);

    private final TradingProfile profile;
    private final String brokerName;
    private final Config config;
    private final TradeDatabase database;
    private final ResilientBrokerClient client;
    private final PortfolioManager portfolio;
    private final RiskGate riskGate;
    private final ExitStrategyManager exitStrategyManager;
    private final Phase2ExitStrategies phase2ExitStrategies;
    private final TimeDecayExitManager timeDecayExitManager;
    private final TrailingTargetManager trailingTargetManager;
    private final java.util.concurrent.ConcurrentMap<String,Excursion> excursions =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void sampleExitPath(TradePosition lot, double entry, double quantity, double price) {
        if (lot.entryTime()==null || lot.entryPrice()!=entry || lot.quantity()!=quantity) return;
        var point = excursions.compute(lot.symbol(),(s,prior)->
                Excursion.observe(prior,lot.entryTime(),entry,quantity,price));
        if (point!=null) {
            logger.info("EXIT_PATH symbol={} entered={} peakBps={} troughBps={} markBps={} givebackBps={} stop={} target={}",
                    lot.symbol(),point.entered(),point.peakBps(),point.troughBps(),point.lastBps(),
                    point.peakBps()-point.lastBps(),lot.stopLoss(),lot.takeProfit());
        }
    }
    private final SmartOrderTypeSelector orderTypeSelector;
    private final TestModeSimulator testSimulator;
    private final ConfigSelfHealer configSelfHealer;
    private final double capital;

    /** Symbols with an active breakeven stop already placed — prevents cancel+replace every cycle. */
    // Original lot snapshot for a tighter in-memory floor not yet committed.
    private final java.util.Map<String, TradePosition> pendingFloor =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> breakevenStopsActive = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Live reads of ProfileManager's per-cycle market snapshot — always the latest value, not captured at construction. */
    private final DoubleSupplier latestVix;
    private final Supplier<MarketRegime> latestRegime;
    private final DoubleSupplier latestEquity;

    /** Feeds ProfileManager's todayPnL — stays there because the daily-loss/profit-target entry gates read it directly. */
    private final BiConsumer<String, Double> updateDailyPnLFn;

    /** EOD-exit-executed-today guard. Per-instance (one ExitEvaluator per ProfileManager), so owned directly rather than shared. */
    private LocalDate eodExitExecutedDate = null;
    private String urgentIncidentReason = "URGENT_STATE_UNKNOWN";

    String urgentIncidentReason() { return urgentIncidentReason; }

    ExitEvaluator(TradingProfile profile, String brokerName, Config config, TradeDatabase database,
                  ResilientBrokerClient client, PortfolioManager portfolio, RiskGate riskGate,
                  ExitStrategyManager exitStrategyManager, Phase2ExitStrategies phase2ExitStrategies,
                  TimeDecayExitManager timeDecayExitManager, TrailingTargetManager trailingTargetManager,
                  SmartOrderTypeSelector orderTypeSelector, TestModeSimulator testSimulator,
                  ConfigSelfHealer configSelfHealer, double capital,
                  DoubleSupplier latestVix, Supplier<MarketRegime> latestRegime, DoubleSupplier latestEquity,
                  BiConsumer<String, Double> updateDailyPnLFn) {
        this.profile = profile;
        this.brokerName = brokerName;
        this.config = config;
        this.database = database;
        this.client = client;
        this.portfolio = portfolio;
        this.riskGate = riskGate;
        this.exitStrategyManager = exitStrategyManager;
        this.phase2ExitStrategies = phase2ExitStrategies;
        this.timeDecayExitManager = timeDecayExitManager;
        this.trailingTargetManager = trailingTargetManager;
        this.orderTypeSelector = orderTypeSelector;
        this.testSimulator = testSimulator;
        this.configSelfHealer = configSelfHealer;
        this.capital = capital;
        this.latestVix = latestVix;
        this.latestRegime = latestRegime;
        this.latestEquity = latestEquity;
        this.updateDailyPnLFn = updateDailyPnLFn;
    }

    /** Live exits require a clean order book. Only the simulation path cancels orders. */
    void cancelExistingOrders(String profilePrefix, String symbol) {
        if (!prepareReplacementExit(profilePrefix, symbol, null)) {
            throw new IllegalStateException("Working broker orders retained for " + symbol);
        }
    }

    boolean prepareReplacementExit(String profilePrefix, String symbol, Double strategyStop) {
        if (client.hasDurableSellSafety()) {
            return prepareLiveExit(profilePrefix, symbol, strategyStop, null);
        }
        try {
            var openOrders = client.getOpenOrders(symbol);
            if (openOrders == null || !openOrders.isArray()) {
                throw new IllegalStateException("Invalid broker open orders response");
            }
            var orderIds = new java.util.LinkedHashSet<String>();
            for (var order : openOrders) {
                String orderId = order.path("id").textValue();
                if (orderId == null || orderId.isBlank() || !orderIds.add(orderId)) {
                    throw new IllegalStateException("Missing or duplicate broker order ID");
                }
            }
            for (String orderId : orderIds) {
                client.cancelOrder(orderId);
                // A DELETE response and absence from an open-order listing are
                // not proof of cancellation: this order may be filling right now.
                var finalOrder = client.getOrderById(orderId);
                if (!isTerminalCancelWithoutFill(finalOrder)) {
                    throw new IllegalStateException("Cancel/fill race or non-terminal order status for " + orderId);
                }
            }
            var afterCancel = client.getOpenOrders(symbol);
            if (afterCancel == null || !afterCancel.isArray() || !afterCancel.isEmpty()) {
                throw new IllegalStateException("Cancellation remains pending at broker");
            }
            return true;
        } catch (Exception e) {
            logger.error("{} {}: cannot confirm terminal cancellation; replacement SELL blocked",
                profilePrefix, symbol, e);
            throw new IllegalStateException("Broker order cancellations not confirmed for " + symbol, e);
        }
    }

    private void requireFlatEodOrderBook() {
        if (client.hasDurableSellSafety()) {
            var orders = client.getOpenOrders(null);
            if (orders == null || !orders.isArray() || !orders.isEmpty()) {
                throw new IllegalStateException("End-of-day order book is pending or unknown");
            }
        }
    }

    void requireUrgentExitReady(String prefix, String symbol, double quantity) {
        requireUrgentExitReady(prefix, symbol, quantity, null);
    }

    void requireUrgentExitReady(String prefix, String symbol, double quantity, Instant close) {
        if (client.hasDurableSellSafety() && close == null) {
            throw new IllegalStateException("Verified regular-session deadline unavailable");
        }
        requireBeforeClose(close);
        if (!client.hasDurableSellSafety()) {
            cancelExistingOrders(prefix, symbol);
        } else if (!prepareLiveExit(prefix, symbol, null, quantity, close)) {
            throw new IllegalStateException("Urgent exit awaits broker reconciliation for " + symbol);
        }
    }

    private static void requireBeforeClose(Instant close) {
        if (close != null && !Instant.now().isBefore(close)) {
            throw new IllegalStateException("Regular session deadline elapsed");
        }
    }

    private boolean prepareLiveExit(String prefix, String symbol, Double strategyStop, Double urgentQuantity) {
        return prepareLiveExit(prefix, symbol, strategyStop, urgentQuantity, null);
    }

    private boolean prepareLiveExit(String prefix, String symbol, Double strategyStop, Double urgentQuantity, Instant close) {
        return prepareLiveExit(prefix, symbol, strategyStop, urgentQuantity, close, null);
    }

    private boolean prepareLiveExit(String prefix, String symbol, Double strategyStop, Double urgentQuantity, Instant close,
            TradeDatabase.UrgentRetryOwner owner) {
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            return prepareLiveExitLocked(prefix, symbol, strategyStop, urgentQuantity, close, owner);
        }
    }

    boolean prepareLocalStop(String prefix, String symbol, double expected, Double threshold, Instant close) {
        if (!Double.isFinite(expected) || expected <= 0) throw new IllegalStateException("Invalid local stop size");
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            boolean ready = prepareLiveExitLocked(prefix, symbol, threshold, null, close, null, expected);
            requireBeforeClose(close);
            return ready;
        }
    }

    private boolean prepareLiveExitLocked(String prefix, String symbol, Double strategyStop, Double urgentQuantity,
                                          Instant close, TradeDatabase.UrgentRetryOwner owner) {
        return prepareLiveExitLocked(prefix, symbol, strategyStop, urgentQuantity, close, owner, null);
    }

    private boolean prepareLiveExitLocked(String prefix, String symbol, Double strategyStop, Double urgentQuantity,
                                          Instant close, TradeDatabase.UrgentRetryOwner owner, Double expectedLocalQuantity) {
        requireBeforeClose(close);
        if (owner != null && (urgentQuantity == null || owner.quantity() != urgentQuantity
                || !database.hasOpenUrgentRetryOwner(brokerName, symbol, owner))) {
            throw new IllegalStateException("Original urgent retry lot changed");
        }
        if (urgentQuantity != null) {
            database.rememberUrgentExit(brokerName, symbol, System.currentTimeMillis(), "urgent full exit requested");
        }
        boolean pending = database.hasPendingExitAmendment(brokerName, symbol);
        if (pending && urgentQuantity == null) {
            throw new IllegalStateException("Prior protected exit awaits fill reconciliation for " + symbol);
        }
        var orders = client.getOpenOrders(symbol);
        if (orders == null || !orders.isArray()) throw new IllegalStateException("Unknown broker order state");
        if (pending && orders.isEmpty()) {
            if (!ProtectedExitAmendment.recoverTerminalNoFill(client, database, brokerName, symbol, urgentQuantity, owner)) {
                throw new IllegalStateException("Prior protected exit awaits fill reconciliation for " + symbol);
            }
            orders = client.getOpenOrders(symbol);
            if (orders == null || !orders.isArray()) throw new IllegalStateException("Unknown broker order state");
        }
        var positions = client.getPositions();
        if (positions == null) throw new IllegalStateException("Broker position inventory unavailable");
        var matching = positions.stream().filter(p -> symbol.equalsIgnoreCase(p.symbol())).toList();
        // Duplicate/contradictory rows are unknown, never permission to select the
        // first long and mutate its orders. Exactly one authoritative long is required.
        double quantity = matching.size() == 1 && matching.getFirst().isConfirmedLong()
                ? matching.getFirst().quantity() : Double.NaN;
        if (!Double.isFinite(quantity) || quantity <= 0 || (urgentQuantity != null && quantity != urgentQuantity)
                || (expectedLocalQuantity != null && quantity != expectedLocalQuantity)) {
            throw new IllegalStateException("Broker long quantity unavailable or changed");
        }
        if (!orders.isEmpty()) {
            if (strategyStop != null && PositionProtectionAuditor.hasMatchingStopMarket(orders, symbol, quantity, strategyStop)) {
                logger.warn("{} {} awaiting execution of working broker stop", prefix, symbol);
                return false;
            }
            if (urgentQuantity != null) {
                requireBeforeClose(close);
                var outcome = owner == null
                        ? ProtectedExitAmendment.request(client, database, brokerName, symbol, quantity, orders, close)
                        : ProtectedExitAmendment.requestOwnedUrgent(client, database, brokerName, symbol, quantity, orders, close, owner);
                TradingWebSocketHandler.broadcastActivity(prefix + " " + symbol
                        + " urgent protected exit " + outcome + "; awaiting authoritative broker fill", "WARN");
                return false;
            }
            throw new IllegalStateException("Working broker orders retained; exit requires reconciliation for " + symbol);
        }
        var after = client.getOpenOrders(symbol);
        if (after == null || !after.isArray() || !after.isEmpty()) {
            throw new IllegalStateException("Broker order inventory changed or unavailable");
        }
        return true;
    }

    /** A planned capital-release exit must not tear down a working order group. */
    boolean prepareTimeDecayExit(String profilePrefix, String symbol, double expectedQuantity, double requiredStop) {
        if (!client.hasDurableSellSafety()) {
            cancelExistingOrders(profilePrefix, symbol);
            return true;
        }
        if (database.hasPendingExitAmendment(brokerName, symbol)) {
            throw new IllegalStateException("Prior protected exit awaits fill reconciliation for " + symbol);
        }
        var orders = client.getOpenOrders(symbol);
        if (orders == null || !orders.isArray()) throw new IllegalStateException("Unknown broker order state");
        var liveQuantity = sellableQuantity(symbol, expectedQuantity);
        if (!Double.isFinite(expectedQuantity) || expectedQuantity <= 0 || liveQuantity != expectedQuantity) {
            throw new IllegalStateException("Time-decay exit quantity changed; re-evaluate next cycle");
        }
        // Do not consume a held position on the basis of a stale empty order snapshot.
        var after = client.getOpenOrders(symbol);
        if (after == null || !after.isArray()) throw new IllegalStateException("Unknown broker order state");
        if (orders.isEmpty() && after.isEmpty()) return true;
        if (!PositionProtectionAuditor.hasMatchingStopMarket(after, symbol, liveQuantity, requiredStop)) {
            throw new IllegalStateException("Timed exit unresolved: broker stop-market coverage unavailable");
        }
        String message = String.format("[%s] %s time-decay exit deferred to preserve the working broker stop; "
            + "position remains open beyond the strategy deadline", profile.name(), symbol);
        logger.warn("{} {}", profilePrefix, message);
        TradingWebSocketHandler.broadcastActivity(message, "WARN");
        return false;
    }

    /** Only terminal no-fill cancellation permits a replacement SELL. */
    static boolean isTerminalCancelWithoutFill(com.fasterxml.jackson.databind.JsonNode order) {
        return com.trading.api.ResilientBrokerClient.isConfirmedNoFillCancellation(order);
    }

    /**
     * A quote is not a broker execution. Production tracked SELLs must book
     * Alpaca's filled_avg_price. The quote fallback is for pre-existing mocked
     * clients in unit tests that do not have a durable broker execution gateway.
     */
    private double filledExitPrice(String symbol, double quote) {
        return client.hasDurableSellSafety()
            ? client.getConfirmedSellFillPrice(symbol) : quote;
    }

    /** One recovery attempt only, with no cancellation or replacement of existing orders. */
    void verifyOrRecoverOrphanStop(String symbol, double quantity, double stopPrice) {
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            var orders = client.getOpenOrders(symbol);
            if (PositionProtectionAuditor.hasSufficientBrokerStop(orders, symbol, quantity)) return;
            if (orders == null || !orders.isArray() || !orders.isEmpty()
                    || !Double.isFinite(quantity) || quantity <= 0
                    || !Double.isFinite(stopPrice) || stopPrice <= 0
                    || database.hasPendingExitAmendment(brokerName, symbol)
                    || database.getBrokerEntryIntent(brokerName, symbol) != null
                    || database.getBrokerExitIntent(brokerName, symbol) != null) {
                throw new IllegalStateException("Orphan stop recovery requires an empty, verified order book and clear journal");
            }
            var positions = client.getPositions();
            if (positions == null) throw new IllegalStateException("Position inventory unavailable");
            var matching = positions.stream().filter(p -> symbol.equalsIgnoreCase(p.symbol())).toList();
            if (matching.size() != 1 || !matching.getFirst().isConfirmedLong()
                    || matching.getFirst().quantity() != quantity) {
                throw new IllegalStateException("Orphan long quantity changed or ambiguous");
            }
            var latest = client.getOpenOrders(symbol);
            if (PositionProtectionAuditor.hasSufficientBrokerStop(latest, symbol, quantity)) return;
            if (latest == null || !latest.isArray() || !latest.isEmpty()) {
                throw new IllegalStateException("Order inventory changed during orphan recovery");
            }
            client.placeNativeStopOrder(symbol, quantity, stopPrice);
            if (!PositionProtectionAuditor.hasCoveringBrokerStopAtPrice(client.getOpenOrders(symbol), symbol, quantity,
                    java.math.BigDecimal.valueOf(stopPrice).setScale(2, java.math.RoundingMode.HALF_UP).doubleValue())) {
                throw new IllegalStateException("Orphan stop submission awaiting verification");
            }
        }
    }

    /** PATCH the existing stop; keep its OCO take-profit sibling and never cancel protection first. */
    void raiseBrokerStop(String symbol, double stopPrice, double trackedQty) {
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            if (client.hasDurableSellSafety() && database.hasPendingExitAmendment(brokerName, symbol)) {
                throw new IllegalStateException("Protected exit amendment pending; preserve linked stop identity");
            }
            raiseBrokerStopLocked(symbol, stopPrice, trackedQty);
        }
    }

    private void raiseBrokerStopLocked(String symbol, double stopPrice, double trackedQty) {
        if (!Double.isFinite(stopPrice) || stopPrice <= 0) throw new IllegalArgumentException("Invalid stop price");
        // PATCH transmits cents. Round a raised floor up, never ask for a weaker price
        // or compare the accepted cent price with an unsendable sub-cent value.
        stopPrice = java.math.BigDecimal.valueOf(stopPrice)
                .setScale(2, java.math.RoundingMode.CEILING).doubleValue();
        double positionQty = sellableQuantity(symbol, trackedQty);
        var orders=client.getOpenOrders(symbol);
        // Validate the complete book before the first PATCH. Checking only afterwards can
        // modify multiple stops, a malformed order, or a leg for the wrong residual quantity.
        if (!PositionProtectionAuditor.hasSufficientBrokerStop(orders, symbol, positionQty)) {
            throw new IllegalStateException("Cannot establish unique working stop coverage before raise");
        }
        boolean found=false;
        for (var order:orders) {
            String type=order.path("type").asText("");
            String status=order.path("status").asText("");
            if (symbol.equalsIgnoreCase(order.path("symbol").asText(""))
                && "sell".equals(order.path("side").asText(""))
                && ("stop".equals(type)||"stop_limit".equals(type))
                && ("new".equals(status)||"partially_filled".equals(status))) {
                String id=order.path("id").asText("");
                if (id.isBlank()) throw new IllegalStateException("Working stop has no ID");
                found=true;
                double current=order.path("stop_price").asDouble(Double.NaN);
                if (!Double.isFinite(current) || current <= 0) throw new IllegalStateException("Invalid working stop price");
                if (current < stopPrice) {
                    client.replaceOrder(id,null,null,stopPrice);
                }
            }
        }
        if (!found) throw new IllegalStateException("No confirmed working broker stop to raise");
        var after = client.getOpenOrders(symbol);
        if (!PositionProtectionAuditor.hasCoveringBrokerStopAtPrice(after, symbol, positionQty, stopPrice)) {
            throw new IllegalStateException("Broker stop replacement pending verification");
        }
    }

    /**
     * Central cleanup for every exit path. Keeps riskGate.globalHeldSymbols(), riskGate.scalpHeldSymbols(),
     * trailingTargetManager, and breakevenStopsActive in sync regardless of how a position exits
     * (TP, SL, time-based, EOD, reconciliation, regime flip, cleanup).
     */
    void clearPositionTracking(String symbol) {
        excursions.remove(symbol);
        riskGate.globalHeldSymbols().remove(symbol);
        riskGate.scalpHeldSymbols().remove(symbol);
        trailingTargetManager.removePosition(symbol);
        pendingFloor.remove(symbol);
        breakevenStopsActive.remove(symbol);
        entryAnchored.remove(symbol);
        database.deleteBotState("trailing:" + symbol + ":" + brokerName);
    }

    /**
     * Arm the re-entry cooldown + last-exit-price gate after a forced exit
     * (time-based, max-loss, stop-loss). Without this, forced exits skip the
     * same-day re-entry protection applied by handleSell, producing churn
     * (e.g. time-exit TLT → immediately re-buy TLT on next cycle's RSI signal).
     */
    void applyPostExitCooldown(String symbol, double exitPrice, double pnl,
                                String profilePrefix, String exitKind) {
        long cooldownMs = config.getStopLossCooldownMs();
        riskGate.stopLossCooldowns().put(symbol, System.currentTimeMillis() + cooldownMs);
        if (pnl < 0) {
            riskGate.lastExitPrices().put(symbol, exitPrice);
            if (riskGate.postLossCooldown() != null) {
                long lossAt=System.currentTimeMillis();
                long appliedCooldown=riskGate.postLossCooldown().recordLoss(symbol, lossAt);
                riskGate.consecutiveStopLosses().put(symbol, riskGate.postLossCooldown().getConsecutiveLosses(symbol));
                database.saveBotState("cooldown:"+symbol,
                    (lossAt+appliedCooldown)+","+riskGate.postLossCooldown().getConsecutiveLosses(symbol));
                database.saveBotState("consec_sl:"+symbol,
                    String.valueOf(riskGate.postLossCooldown().getConsecutiveLosses(symbol)));
            } else {
                riskGate.consecutiveStopLosses().merge(symbol, 1, Integer::sum);
            }
        } else if (pnl > 0) {
            // Matches handleSell's own inline win-handling: a win clears any stale gate from an
            // earlier loss on this symbol too, not just the consecutive-loss counter. Before this,
            // every forced-exit caller of this method (time_decay, scalp_timeout, regime_flip,
            // pre_earnings, reconciliation) could win right after a qualifying prior loss and leave
            // the 1%-price-improvement gate armed at the OLD (lower) exit price indefinitely.
            riskGate.lastExitPrices().remove(symbol);
            riskGate.consecutiveStopLosses().remove(symbol);
            if (riskGate.postLossCooldown() != null) riskGate.postLossCooldown().recordWin(symbol);
            database.deleteBotState("cooldown:"+symbol);
            database.deleteBotState("consec_sl:"+symbol);
        }
        CircuitBreakerState cb = riskGate.circuitBreakers().get(brokerName);
        if (cb != null) cb.recordTrade(pnl);
        logger.info("{} {} placed on {}-minute re-entry cooldown after {} exit (pnl=${})",
            profilePrefix, symbol, cooldownMs / 60000, exitKind, String.format("%.2f", pnl));
    }

    /** Symbols whose tracked/DB entry price has already been re-anchored to the broker fill. */
    private final java.util.Set<String> entryAnchored = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Align the tracked position and its DB row with the broker's actual average entry price.
     *
     * handleBuy records the DECISION-time quote as entry; the market order then fills at a
     * slightly different price, and every downstream P&L (DB, dashboard, partial-level progress)
     * inherited that error. Stop and take-profit prices are deliberately left where they are: the
     * native broker stop is already resting at that absolute level, and moving the bot's copy
     * without also replacing the broker order would make the two disagree.
     *
     * Runs once per symbol (cleared by clearPositionTracking) and only for a meaningful difference
     * (>0.01%) that still leaves take-profit above the new entry (a TradePosition invariant).
     */
    TradePosition anchorEntryToFill(String profilePrefix, String symbol, TradePosition position, double fillPrice) {
        if (fillPrice <= 0 || entryAnchored.contains(symbol)) return position;
        double diffPct = Math.abs(fillPrice - position.entryPrice()) / position.entryPrice() * 100.0;
        if (diffPct <= 0.01 || position.takeProfit() <= fillPrice) {
            entryAnchored.add(symbol);
            return position;
        }
        var anchored = new TradePosition(symbol, fillPrice, position.quantity(), position.stopLoss(),
            position.takeProfit(), position.entryTime(), Math.max(position.highestPrice(), fillPrice),
            position.partialExitsExecuted());
        portfolio.setPosition(symbol, Optional.of(anchored));
        database.updateEntryPrice(symbol, brokerName, fillPrice);
        entryAnchored.add(symbol);
        logger.info("{} {}: entry re-anchored to broker fill ${} (decision-time quote was ${}, slippage {}%)",
            profilePrefix, symbol, String.format("%.2f", fillPrice),
            String.format("%.2f", position.entryPrice()), String.format("%.3f", diffPct));
        return anchored;
    }

    /**
     * Re-arm broker-side protection for the shares that remain after a PARTIAL exit.
     *
     * Every partial-exit path first calls {@link #cancelExistingOrders} (it must, to free the shares
     * being sold), which also cancels the position's native stop. Before 2026-09-22 nothing placed a
     * new one, so a runner/partial position sat with NO broker-side stop until the next trailing
     * update or breakeven trigger — the 2026-09-21 review measured all 6 partial exits that day
     * unprotected for 17–60+ min (and, because the exit also armed pendingExitOrders, the bot's own
     * polling skipped the symbol too). Placing the stop for only the REMAINING quantity is safe even
     * while the partial market sell is still settling: Alpaca reserves the pending sell's shares and
     * this order needs only the rest.
     *
     * @param stopPrice the stop to protect the remainder with (already-locked level for a runner,
     *                  the tracked stop otherwise); clamped below the market so Alpaca never sees a
     *                  sell-stop above the current price.
     */
    void placeStopForRemainder(String profilePrefix, String symbol, double remainingQty,
                               double stopPrice, double currentPrice) {
        if (testSimulator != null) return;
        if (remainingQty <= 0 || remainingQty * currentPrice < 1.0) {
            logger.debug("{} {}: no stop needed for remainder {} (dust/none)", profilePrefix, symbol, remainingQty);
            return;
        }
        double stop = Math.min(stopPrice, currentPrice - 0.01);
        try {
            client.placeNativeStopOrder(symbol, remainingQty, stop);
            logger.info("{} {}: ✅ Native stop re-armed for remaining {} shares @ ${} after partial exit",
                profilePrefix, symbol, String.format("%.4f", remainingQty), String.format("%.2f", stop));
        } catch (Exception e) {
            // Same loud signal as the entry path: a position with no broker-side stop is only
            // protected by the 20s polling loop.
            logger.error("{} {}: 🚨 NATIVE STOP FAILED after partial exit ({}). Remainder protected ONLY by client-side polling.",
                profilePrefix, symbol, e.getMessage());
            TradingWebSocketHandler.broadcastActivity(
                String.format("[%s] 🚨 BROKER STOP FAILED after partial exit: %s — only client-side stop active.",
                    profile.name(), symbol), "ERROR");
        }
    }

    /**
     * Quantity a signal-sell should actually send: the tracked quantity capped by what the broker
     * really holds. TradePosition.quantity() is the ORIGINAL size and is never reduced by partial
     * exits, so selling it verbatim after a partial would ask Alpaca for more shares than exist.
     * Falls back to the tracked quantity when the broker position cannot be read.
     */
    double sellableQuantity(String symbol, double trackedQty) {
        java.util.List<com.trading.api.model.Position> positions;
        try {
            positions = client.getPositions();
        } catch (Exception e) {
            if (client.hasDurableSellSafety()) throw new IllegalStateException("Cannot establish live exit quantity", e);
            return trackedQty;
        }
        if (positions != null) {
            for (var p : positions) {
                if (!symbol.equalsIgnoreCase(p.symbol())) continue;
                if (!p.isConfirmedLong()) throw new IllegalStateException("Broker position is not long");
                return client.hasDurableSellSafety() ? p.quantity() : Math.min(trackedQty, p.quantity());
            }
        }
        if (client.hasDurableSellSafety()) throw new IllegalStateException("No broker long position for signal exit");
        return trackedQty;
    }

    void handleSell(String symbol, double currentPrice, TradePosition position,
                    String profilePrefix) throws Exception {
        handleSell(symbol, currentPrice, position, profilePrefix, null);
    }

    void handleSell(String symbol, double currentPrice, TradePosition position,
                    String profilePrefix, Instant verifiedClose) throws Exception {

        double pnl = position.calculatePnL(currentPrice);

        logger.info("[SELL_SIGNAL] {} {} reference=${} entry=${} pnl=${} reason=signal_sell",
            profile.name(), symbol, String.format("%.2f", currentPrice),
            String.format("%.2f", position.entryPrice()), String.format("%.2f", pnl));

        // Place sell order (skip if in test mode)
        if (testSimulator == null) {
            double sellQty = sellableQuantity(symbol, position.quantity());
            // Cancel existing orders to free up held shares
            cancelExistingOrders("[" + profile.name() + "]", symbol);

            // Determine optimal order type for signal-based exit
            // BUG FIX (2026-09-20): the 10-arg constructor below defaults qty to 0.0, so Rule 6b's
            // "isFractionalOrder = ctx.qty() > 0 && ..." check in SmartOrderTypeSelector could never
            // be true here — meaning the Sep 11 2026 fix (commit 14d6b9e0, extending Rule 6b to
            // sells) never actually took effect for this call site despite being reported fixed.
            // This is exactly the call site that produced the OIH duplicate-trade incident it was
            // meant to close. Must pass the real quantity so fractional sells are correctly forced
            // to MARKET instead of a limit order that can sit unfilled.
            var orderCtx = new OrderContext(
                symbol, "sell", currentPrice, latestEquity.getAsDouble(), latestVix.getAsDouble(), latestRegime.get(),
                profile.strategyType(), true, false, false, sellQty
            );
            var orderDecision = orderTypeSelector.selectOrderType(orderCtx);
            if (client.hasDurableSellSafety()) {
                submitDiscretionaryExit(symbol, sellQty, verifiedClose);
            } else {
                client.placeOrder(symbol, sellQty, "sell",
                        orderDecision.orderType(), orderDecision.timeInForce(), orderDecision.limitPrice());
            }
            currentPrice = filledExitPrice(symbol, currentPrice);
            pnl = (currentPrice-position.entryPrice())*sellQty;
        }

        // Update portfolio and cross-profile tracker
        portfolio.setPosition(symbol, Optional.empty());
        clearPositionTracking(symbol);

        // Set re-entry cooldown to prevent immediate re-buy
        long cooldownMs = config.getStopLossCooldownMs();
        riskGate.stopLossCooldowns().put(symbol, System.currentTimeMillis() + cooldownMs);
        logger.info("{} {} placed on {}-minute re-entry cooldown after sell", profilePrefix, symbol, cooldownMs / 60000);

        // Record exit price for loss exits — require price improvement before re-entry
        if (pnl < 0) {
            riskGate.lastExitPrices().put(symbol, currentPrice);
            logger.info("{} {} recorded loss exit at ${} — re-entry requires {}% price improvement",
                profilePrefix, symbol, String.format("%.2f", currentPrice), RiskGate.MIN_PRICE_IMPROVEMENT_PERCENT);
            // Tier 1.1: feed per-symbol post-loss cooldown (escalates after consecutive losses).
            if (riskGate.postLossCooldown() != null) {
                long applied = riskGate.postLossCooldown().recordLoss(symbol, System.currentTimeMillis());
                int consecLosses = riskGate.postLossCooldown().getConsecutiveLosses(symbol);
                riskGate.consecutiveStopLosses().put(symbol, consecLosses);
                logger.info("{} {} post-loss cooldown applied: {}h ({} consec losses)",
                    profilePrefix, symbol, applied / (60L * 60 * 1000), consecLosses);
                // Persist so the cooldown survives a restart
                long expiryMs = System.currentTimeMillis() + applied;
                database.saveBotState("cooldown:" + symbol,
                    expiryMs + "," + consecLosses);
                database.saveBotState("consec_sl:" + symbol, String.valueOf(consecLosses));
                logger.info("[COOLDOWN_START] {} {} post-loss cooldown={}h consec={}",
                    profile.name(), symbol, applied / (60L * 60 * 1000), consecLosses);
            } else {
                riskGate.consecutiveStopLosses().merge(symbol, 1, Integer::sum);
            }
        } else {
            // Profitable exit — allow free re-entry at any price, reset consecutive SL counter.
            riskGate.lastExitPrices().remove(symbol);
            riskGate.consecutiveStopLosses().remove(symbol);
            if (riskGate.postLossCooldown() != null) {
                riskGate.postLossCooldown().recordWin(symbol);
                // Clear persisted state for this symbol — no active cooldown
                database.deleteBotState("cooldown:" + symbol);
                database.deleteBotState("consec_sl:" + symbol);
            }
            logger.debug("{} {} consecutive SL counter reset after profitable exit", profilePrefix, symbol);
        }

        // Tier 3.10: feed circuit breaker (per-broker session breaker on consecutive $-losses).
        CircuitBreakerState cb = riskGate.circuitBreakers().get(brokerName);
        if (cb != null) cb.recordTrade(pnl);

        // Close trade in database
        database.closeTrade(symbol, Instant.now(), currentPrice, pnl, brokerName, "signal_sell");
        updateDailyPnLFn.accept(profilePrefix, pnl);

        // Broadcast trade event
        TradingWebSocketHandler.broadcastTradeEvent(
            symbol, "SELL", currentPrice, position.quantity(),
            profile.name() + " Profile (P&L: $" + String.format("%.2f", pnl) + ")"
        );
    }

    boolean preserveRaisedFloor(TradePosition before, TradePosition raised) {
        String symbol = before.symbol();
        if (!(raised.stopLoss() > before.stopLoss()) || !Double.isFinite(raised.stopLoss())
                || !symbol.equals(raised.symbol()) || !java.util.Objects.equals(before.entryTime(), raised.entryTime())
                || before.quantity() != raised.quantity()) return false;
        if (!client.hasDurableSellSafety()) {
            portfolio.setPosition(symbol, Optional.of(raised));
            database.updateStop(symbol, brokerName, raised.stopLoss());
            return true;
        }
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            if (!portfolio.getPosition(symbol).filter(before::equals).isPresent()) return false;
            boolean saved = persistFloor(before, raised);
            // Do not drop the in-process threshold on a storage failure. A failed
            // identity check cannot authorize a PATCH to a possibly different lot.
            portfolio.setPosition(symbol, Optional.of(raised));
            if (!saved) {
                logger.error("Raised stop is local only; verify persisted lot and broker protection");
                TradingWebSocketHandler.broadcastActivity(
                        "Raised stop persistence unverified. Check the lot and broker protection.", "ERROR");
            }
            return saved;
        }
    }

    private boolean persistFloor(TradePosition original, TradePosition raised) {
        String symbol = original.symbol();
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            if (portfolio.getPosition(symbol).filter(original::equals).isEmpty()) return false;
            TradePosition from = pendingFloor.getOrDefault(symbol, original);
            if (!java.util.Objects.equals(from.entryTime(), original.entryTime())
                    || from.quantity() != original.quantity()) return false;
            if (!database.raiseOpenLotStop(symbol, brokerName, from.entryTime(),
                    from.quantity(), from.stopLoss(), raised.stopLoss())) {
                pendingFloor.putIfAbsent(symbol, original);
                return false;
            }
            pendingFloor.remove(symbol);
            return true;
        }
    }

    void updateTrailingStop(String symbol, double currentPrice, TradePosition position,
                             String profilePrefix) {

        double trailingStopPercent = profile.trailingStopPercent() / 100.0;

        // Base trailing stop: lifts at a fixed percentage below highest price
        var updatedPosition = position.updateTrailingStop(currentPrice, trailingStopPercent);

        // Multi-level tighter trail: at +1% profit trail 0.5% below price, at +2% trail 0.3%.
        // This protects gains more aggressively once a position is solidly profitable,
        // without changing the initial stop distance on new entries.
        double multiLevelStop = trailingTargetManager.updateTrailingStop(position, currentPrice);
        if (multiLevelStop > updatedPosition.stopLoss()) {
            updatedPosition = new TradePosition(
                symbol, position.entryPrice(), position.quantity(),
                multiLevelStop, position.takeProfit(), position.entryTime(),
                Math.max(position.highestPrice(), currentPrice), position.partialExitsExecuted()
            );
        }

        // Persist the tighter stop if it moved up
        if (updatedPosition.stopLoss() > position.stopLoss()) {
            if (!preserveRaisedFloor(position, updatedPosition)) return;
            // Persist trailing-target state so it survives a JVM restart.
            // Without this, the multi-level trail level resets to 0 on redeploy and the
            // stop reverts to entry-time calculation, potentially giving back captured gains.
            String trailingEncoded = trailingTargetManager.getEncodedState(symbol);
            if (trailingEncoded != null) {
                database.saveBotState("trailing:" + symbol + ":" + brokerName, trailingEncoded);
            }

            logger.info("{} {}: Trailing stop updated: ${} -> ${}",
                profilePrefix, symbol,
                String.format("%.2f", position.stopLoss()),
                String.format("%.2f", updatedPosition.stopLoss()));

            // Replace the native Alpaca stop order at the new level.
            // Without this, the original lower stop stays on Alpaca and fires too early:
            // e.g. position gains 1%, trailing stop raised to entry, but old stop at entry-1%
            // still on Alpaca → next pullback to entry-1% triggers the stale order, exiting
            // at a loss despite the in-memory trailing stop being at entry (breakeven).
            try {
                raiseBrokerStop(symbol, updatedPosition.stopLoss(), position.quantity());
                logger.info("{} {}: Broker stop replaced at ${} (trailing update)",
                    profilePrefix, symbol, String.format("%.2f", updatedPosition.stopLoss()));
            } catch (Exception stopEx) {
                logger.warn("{} {}: Could not replace broker stop after trailing update ({}); in-memory stop still active",
                    profilePrefix, symbol, stopEx.getMessage());
            }
        }
    }

    /**
     * Check ALL Alpaca positions for max loss and time-based exits.
     * This includes positions not in current target symbols (e.g., from previous market regimes).
     * Only the MAIN profile should execute exits to avoid duplicate orders.
     */
    void checkAllPositionsForRiskExits(String profilePrefix) {
        checkAllPositionsForRiskExits(profilePrefix, null);
    }

    // Stop evaluation is independent of candidate eligibility and discretionary filters.
    // Never use a missing market_value (deserialized as zero) as a loss signal.
    static double verifiedMark(com.trading.api.model.Position p) {
        if (p == null || !p.isConfirmedLong() || !Double.isFinite(p.avgEntryPrice())
                || p.avgEntryPrice() <= 0) return Double.NaN;
        double mark = p.marketValue() / p.quantity();
        return Double.isFinite(mark) && mark > 0 ? mark : Double.NaN;
    }

    static boolean breached(TradePosition position, double mark, double maxLossPct) {
        return Double.isFinite(mark) && mark > 0
                && ((Double.isFinite(position.stopLoss()) && position.stopLoss() > 0 && position.isStopLossHit(mark))
                || (Double.isFinite(maxLossPct) && maxLossPct > 0 && maxLossPct < 100
                        && mark <= position.entryPrice() * (1.0 - maxLossPct / 100.0)));
    }

    // Same normal (non-bypass) durable market gateway as placeOrder for SELL,
    // with an extra check at the last transport boundary.
    void submitDiscretionaryExit(String symbol, double quantity, Instant deadline) {
        if (client.hasDurableSellSafety()) {
            if (deadline == null) throw new IllegalStateException("Missing verified close");
            requireBeforeClose(deadline);
            client.placeEodSellBefore(symbol, quantity, deadline);
        } else {
            client.placeOrder(symbol, quantity, "sell", "market", "day", null);
        }
    }

    void submitRiskExit(String symbol, double quantity, Instant deadline) {
        if (client.hasDurableSellSafety()) {
            if (deadline == null) throw new IllegalStateException("Missing verified close");
            requireBeforeClose(deadline);
            client.placeUrgentSellBefore(symbol, quantity, deadline);
        } else {
            client.placeOrderDirect(symbol, quantity, "sell", "market", "day", null);
        }
    }

    boolean checkAllPositionsForRiskExits(String profilePrefix, Instant verifiedClose) {
        return checkAllPositionsForRiskExits(profilePrefix, verifiedClose, new java.util.HashSet<>(), false);
    }

    boolean checkAllPositionsForRiskExits(String profilePrefix, Instant verifiedClose,
                                          Set<String> handledLosses, boolean lossOnly) {
        boolean complete = true;
        boolean durable = client.hasDurableSellSafety();
        if (durable && (verifiedClose == null || !Instant.now().isBefore(verifiedClose))) return false;
        if (!config.isMaxLossExitEnabled()) {
            return false; // Feature disabled
        }

        // PDT circuit breaker: skip sell attempts if Alpaca recently rejected with 403 PDT
        if (System.currentTimeMillis() < riskGate.staticPdtBlockedUntil()) {
            logger.debug("{} Skipping risk exits — PDT blocked for {} more seconds",
                profilePrefix, (riskGate.staticPdtBlockedUntil() - System.currentTimeMillis()) / 1000);
            return false;
        }

        try {
            var allPositions = client.getPositions();
            // Non-MAIN profiles: only process positions this profile owns to avoid
            // touching MAIN's positions or triggering orphan recovery on foreign symbols.
            var ownedSymbols = profile.isMainProfile() ? null : portfolio.getAllPositions().keySet();

            // Get current portfolio positions for correlation analysis
            java.util.Map<String, Double> portfolioPositions = new java.util.HashMap<>();
            for (var pos : allPositions) {
                if (pos != null && pos.symbol() != null && Double.isFinite(verifiedMark(pos))) {
                    portfolioPositions.put(pos.symbol(), pos.marketValue());
                }
            }

            // Fetch open DB records once and index by symbol — avoids N full table scans per cycle.
            var openDbRecords = lossOnly ? java.util.List.<TradeDatabase.OpenTradeRecord>of()
                    : database.getOpenTradeRecords(brokerName);
            var openDbRecordsBySymbol = openDbRecords.stream()
                .collect(java.util.stream.Collectors.toMap(
                    r -> r.symbol(), r -> r, (a, b) -> a));

            for (var alpacaPos : allPositions) {
                try {
                if (durable && !Instant.now().isBefore(verifiedClose)) return false;
                if (alpacaPos == null || alpacaPos.symbol() == null || alpacaPos.symbol().isBlank()) {
                    complete = false;
                    continue;
                }
                String symbol = alpacaPos.symbol();
                if (ownedSymbols != null && !ownedSymbols.contains(symbol)) continue;
                if (!alpacaPos.isConfirmedLong()) continue;
                double qty = alpacaPos.quantity();

                if (handledLosses.contains(symbol)) continue;
                // Skip if a sell order was already placed this cycle (prevents duplicate sells)
                if (riskGate.pendingExitOrders().containsKey(brokerName + ":" + symbol)) {
                    logger.debug("{} {} has pending exit order, skipping risk exit check", profilePrefix, symbol);
                    continue;
                }

                // Guard against division by zero for empty positions
                if (qty == 0) {
                    logger.debug("{} Skipping zero-quantity position: {}", profilePrefix, symbol);
                    continue;
                }

                double currentPrice = verifiedMark(alpacaPos);
                if (!Double.isFinite(currentPrice)) {
                    complete = false;
                    logger.warn("{} Risk mark unavailable, preserving orders", profilePrefix);
                    continue;
                }
                double entryPrice = alpacaPos.avgEntryPrice();

                if (entryPrice == 0) {
                    logger.warn("{} Skipping position with zero entry price: {}", profilePrefix, symbol);
                    continue;
                }

                // Get tracked position if exists
                var trackedPos = portfolio.getPosition(symbol);

                // The pre-analysis pass may not act on yesterday's regime or stale
                // time-decay state. Still do the ordinary pass for every untouched lot.
                if (lossOnly && (trackedPos.isEmpty()
                        || !breached(trackedPos.get(), currentPrice, config.getMaxLossPercent()))) continue;
                // A crossed, persisted floor is an exit threshold, not a request for a
                // weaker replacement stop. Restore a single matching lot and let the
                // ordinary loss path below verify the live book, size, deadline and fill.
                if (durable && profile.isMainProfile() && trackedPos.isEmpty() && !lossOnly) {
                    var saved = openDbRecordsBySymbol.get(symbol);
                    if (saved != null && saved.stopLoss() >= entryPrice && currentPrice <= saved.stopLoss()) {
                        if (!Double.isFinite(saved.stopLoss()) || !Double.isFinite(saved.takeProfit())
                                || saved.stopLoss() >= saved.takeProfit() || saved.entryTime() == null
                                || saved.quantity() != qty || saved.entryPrice() != entryPrice
                                || openDbRecords.stream().filter(r -> symbol.equalsIgnoreCase(r.symbol())).count() != 1
                                || database.wasRecentlyClosed(symbol, brokerName, 15 * 60 * 1000L)) {
                            complete = false;
                            continue;
                        }
                        trackedPos = Optional.of(new TradePosition(symbol, entryPrice, qty,
                                saved.stopLoss(), saved.takeProfit(), saved.entryTime(), entryPrice,
                                saved.partialExitsExecuted()));
                        portfolio.setPosition(symbol, trackedPos);
                    }
                }

                // Use enhanced exit strategy if position is tracked
                if (trackedPos.isPresent()) {
                    TradePosition position = trackedPos.get();

                    // One-time re-anchor of the tracked/DB entry price to the broker's real average fill.
                    position = anchorEntryToFill(profilePrefix, symbol, position, entryPrice);
                    // Let the existing loss evaluator own a breached local threshold.
                    // A timed exit must not consume this cycle before the stop is checked.
                    boolean stopHit = durable && breached(position, currentPrice, config.getMaxLossPercent());
                    if (lossOnly && !stopHit) continue;
                    if (stopHit) handledLosses.add(symbol);
                    // Read-only evidence. Never add work ahead of an urgent exit.
                    if (durable && !stopHit && !lossOnly) sampleExitPath(position,entryPrice,qty,currentPrice);

                    // Calculate current volatility (simplified - using price movement)
                    double volatility = Math.abs(currentPrice - entryPrice) / entryPrice;

                    // Pre-earnings force-exit. Tier 2.5 only blocks new ENTRIES; an open position
                    // would otherwise ride straight into the announcement (the META scenario:
                    // bought 2026-04-27, held through 2026-04-30 earnings, gapped down ~10%).
                    if (!stopHit && config.isPreEarningsExitEnabled() && riskGate.earningsCalendar() != null
                            && config.getPreEarningsExitHoursBefore() > 0) {
                        try {
                            boolean approachingEarnings = riskGate.earningsCalendar().isInBlackout(
                                symbol, Instant.now(),
                                config.getPreEarningsExitHoursBefore(), 0);
                            if (approachingEarnings) {
                                var exitDecision = ExitStrategyManager.ExitDecision.fullExit(
                                    ExitStrategyManager.ExitType.EARNINGS_PROTECTION,
                                    String.format("earnings within %dh — pre-emptive exit",
                                        config.getPreEarningsExitHoursBefore()),
                                    currentPrice);
                                logger.warn("{} {} 🗓️ PRE-EARNINGS EXIT — {}",
                                    profilePrefix, symbol, exitDecision.reason());
                                var retryOwner = captureUrgentRetryOwner(symbol, qty);
                                try {
                                    cancelExistingOrders(profilePrefix, symbol);
                                    submitRiskExit(symbol, qty, verifiedClose);
                            currentPrice = filledExitPrice(symbol, currentPrice);
                                    double earningsPnl = (currentPrice - entryPrice) * qty;
                                    portfolio.setPosition(symbol, Optional.empty());
                                    clearPositionTracking(symbol);
                                    database.closeTrade(symbol, Instant.now(), currentPrice, earningsPnl, brokerName, "pre_earnings");
                                    updateDailyPnLFn.accept(profilePrefix, earningsPnl);
                                    applyPostExitCooldown(symbol, currentPrice, earningsPnl, profilePrefix, "PRE_EARNINGS");
                                    TradingWebSocketHandler.broadcastActivity(
                                        String.format("[%s] 🗓️ PRE-EARNINGS EXIT: %s — %s",
                                            profile.name(), symbol, exitDecision.reason()),
                                        "WARN");
                                    riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                                    continue;
                                } catch (PDTRejectedException e) {
                                    riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + millisUntilMarketClose());
                                    logger.warn("{} PDT rejected pre-earnings exit for {}",
                                        profilePrefix, symbol);
                                    continue;
                                } catch (Exception e) {
                                    logger.error("{} Failed pre-earnings exit for {}",
                                        profilePrefix, symbol, e);
                                    queueUrgentExit(new RiskGate.UrgentExit(brokerName, symbol, qty,
                                            "pre-earnings", System.currentTimeMillis(), null, retryOwner));
                                }
                            }
                        } catch (Exception e) {
                            logger.debug("{} Earnings check failed for {}: {}",
                                profilePrefix, symbol, e.getMessage());
                        }
                    }

                    // Winner runner: when TP is first hit, sell 50% at TP and lock a profitable
                    // stop on the remaining 50%, then let it trail higher rather than full-exit.
                    // Level 4 in the partial-exit bitmask = "runner already launched."
                    if (!riskGate.scalpHeldSymbols().contains(symbol)
                            && !client.hasDurableSellSafety()
                            && config.isWinnerRunnerEnabled()
                            && !position.hasPartialExit(4)
                            && position.isTakeProfitHit(currentPrice)) {
                        double lockedStop = position.entryPrice()
                            + (position.takeProfit() - position.entryPrice()) * config.getRunnerLockPct();
                        // Use the profile's own tracked qty (not alpacaPos.quantity() which aggregates
                        // all profiles). If MAIN+EXPERIMENTAL both hold NVDA, Alpaca reports 2×qty
                        // and halfQty would equal the full MAIN position → 403 insufficient-qty error.
                        double halfQty = Math.min(position.quantity() * 0.5, qty);
                        try {
                            cancelExistingOrders(profilePrefix, symbol);
                            client.placeOrderDirect(symbol, halfQty, "sell", "market", "day", null);
                            currentPrice = filledExitPrice(symbol, currentPrice);
                            double runnerPnl = (currentPrice - entryPrice) * halfQty;
                            updateDailyPnLFn.accept(profilePrefix, runnerPnl);
                            database.recordPartialExitFill(symbol, brokerName, halfQty, currentPrice);
                            // Mark all partial levels done (1-3 are superseded; 4 = runner guard)
                            // and raise TP to 1.5× original so the runner half can run further
                            var marked = position.markPartialExit(1).markPartialExit(2)
                                .markPartialExit(3).markPartialExit(4);
                            double runnerTp = position.takeProfit()
                                + (position.takeProfit() - position.entryPrice()) * 0.5;
                            var runnerPos = new TradePosition(
                                symbol, position.entryPrice(), position.quantity(),
                                lockedStop, runnerTp,
                                position.entryTime(), Math.max(position.highestPrice(), currentPrice),
                                marked.partialExitsExecuted());
                            portfolio.setPosition(symbol, Optional.of(runnerPos));
                            database.updatePartialExits(symbol, brokerName, marked.partialExitsExecuted());
                            database.updateStop(symbol, brokerName, lockedStop);
                            double lockedPnlPct = (lockedStop - position.entryPrice()) / position.entryPrice() * 100;
                            logger.info("{} 🏃 RUNNER TP: {} sold half ({} @ ${}) — locked stop ${} (+{}%)",
                                profilePrefix, symbol,
                                String.format("%.4f", halfQty),
                                String.format("%.2f", currentPrice),
                                String.format("%.2f", lockedStop),
                                String.format("%.2f", lockedPnlPct));
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] 🏃 RUNNER TP: %s — half sold at $%.2f, runner stop locked at $%.2f (+%.2f%%)",
                                    profile.name(), symbol, currentPrice, lockedStop, lockedPnlPct), "INFO");
                            // Re-arm the broker stop for the remaining half at the locked level, and do NOT
                            // arm pendingExitOrders: this is a partial exit, the position is still live and
                            // must keep being monitored (pending suspends all risk checks for ~20 min).
                            placeStopForRemainder(profilePrefix, symbol, qty - halfQty, lockedStop, currentPrice);
                            continue;
                        } catch (Exception e) {
                            logger.error("{} Runner TP failed for {}: {}", profilePrefix, symbol, e.getMessage());
                        }
                    }

                    // Flat-position time decay: exit stalled positions held N hours with < threshold% P&L.
                    // Frees capital for better opportunities instead of waiting for EOD exit.
                    if (!stopHit && !riskGate.scalpHeldSymbols().contains(symbol) && timeDecayExitManager.shouldExit(position, currentPrice)) {
                        String tdReason = timeDecayExitManager.getExitReason(position, currentPrice);
                        logger.info("{} ⏰ TIME-DECAY EXIT: {} — {}", profilePrefix, symbol, tdReason);
                        try {
                            if (prepareTimeDecayExit(profilePrefix, symbol, qty, position.stopLoss())) {
                                submitRiskExit(symbol, qty, verifiedClose);
                                currentPrice = filledExitPrice(symbol, currentPrice);
                                double tdPnl = (currentPrice - entryPrice) * qty;
                                portfolio.setPosition(symbol, Optional.empty());
                                clearPositionTracking(symbol);
                                database.closeTrade(symbol, Instant.now(), currentPrice, tdPnl, brokerName, "time_decay");
                                updateDailyPnLFn.accept(profilePrefix, tdPnl);
                                applyPostExitCooldown(symbol, currentPrice, tdPnl, profilePrefix, "TIME_DECAY");
                                TradingWebSocketHandler.broadcastActivity(
                                    String.format("[%s] ⏰ TIME-DECAY EXIT: %s — %s", profile.name(), symbol, tdReason), "WARN");
                                riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                                continue;
                            }
                        } catch (Exception e) {
                            logger.error("{} Time-decay exit failed for {}: {}", profilePrefix, symbol, e.getMessage());
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] %s time-decay exit unresolved; verify broker position and orders",
                                    profile.name(), symbol), "ERROR");
                            if (durable) {
                                // Never attempt a second discretionary sale on an uncertain fill.
                                complete = false;
                                continue;
                            }
                        }
                    }

                    // Scalp-specific timeout: scalp is designed around a minutes-scale thesis (tight
                    // 0.25-0.35%/0.40-0.70% SL/TP), but until 2026-09-03 had no exit faster than the
                    // general MAX_HOLD_TIME_HOURS (4h) absolute cap and EOD flatten — the flat-position
                    // time-decay check above deliberately excludes scalp (its 1h/1.5h scale doesn't fit).
                    // A scalp entry that hasn't hit its own SL/TP within SCALP_MAX_HOLD_MINUTES has
                    // failed its fast-momentum thesis; free the slot rather than let it drift toward the
                    // swing-trade-scale backstops (caught live: an IWM scalp rode 89 minutes unresolved,
                    // only closed because it happened to be near EOD).
                    if (!stopHit && riskGate.scalpHeldSymbols().contains(symbol) && position.entryTime() != null) {
                        long minutesHeld = java.time.Duration.between(position.entryTime(), Instant.now()).toMinutes();
                        if (minutesHeld >= config.getScalpMaxHoldMinutes()) {
                            logger.info("{} ⏱️ SCALP TIMEOUT: {} — held {}min (limit {}min), never resolved via SL/TP",
                                profilePrefix, symbol, minutesHeld, config.getScalpMaxHoldMinutes());
                            try {
                                cancelExistingOrders(profilePrefix, symbol);
                                submitRiskExit(symbol, qty, verifiedClose);
                            currentPrice = filledExitPrice(symbol, currentPrice);
                                double scalpTimeoutPnl = (currentPrice - entryPrice) * qty;
                                portfolio.setPosition(symbol, Optional.empty());
                                clearPositionTracking(symbol);
                                database.closeTrade(symbol, Instant.now(), currentPrice, scalpTimeoutPnl, brokerName, "scalp_timeout");
                                updateDailyPnLFn.accept(profilePrefix, scalpTimeoutPnl);
                                applyPostExitCooldown(symbol, currentPrice, scalpTimeoutPnl, profilePrefix, "SCALP_TIMEOUT");
                                TradingWebSocketHandler.broadcastActivity(
                                    String.format("[%s] ⏱️ SCALP TIMEOUT: %s — held %dmin, never resolved",
                                        profile.name(), symbol, minutesHeld), "WARN");
                                riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                                continue;
                            } catch (Exception e) {
                                logger.error("{} Scalp timeout exit failed for {}: {}", profilePrefix, symbol, e.getMessage());
                            }
                        }
                    }

                    // Evaluate exit decision using enhanced strategy.
                    // Scalp positions bypass partial exits and scale-out at 1R — they exit
                    // cleanly at the stored 0.40% TP or 0.25% SL as a single full-size order.
                    boolean isScalpPosition = riskGate.scalpHeldSymbols().contains(symbol);
                    var exitDecision = exitStrategyManager.evaluateExit(
                        position, currentPrice, volatility, portfolioPositions, isScalpPosition
                    );

                    // Max loss must still be checked when the entry window has closed or
                    // the strategy scan is skipped. Do not wait for a new SELL signal.
                    if (stopHit && exitDecision.type() != ExitStrategyManager.ExitType.STOP_LOSS
                            && exitDecision.type() != ExitStrategyManager.ExitType.CATASTROPHIC_LOSS) {
                        exitDecision = ExitStrategyManager.ExitDecision.fullExit(
                                ExitStrategyManager.ExitType.STOP_LOSS, "Max loss threshold", currentPrice);
                    }
                    if (durable && exitDecision.type() == ExitStrategyManager.ExitType.TAKE_PROFIT) {
                        // Only the dedicated TP pass may act on a target. A native bracket
                        // or missing book is not grounds for a market SELL or urgent retry.
                        continue;
                    }
                    if (exitDecision.type() != ExitStrategyManager.ExitType.NONE) {
                        if (exitDecision.isPartial() && client.hasDurableSellSafety()) {
                            logger.info("{} {} partial exit deferred: preserve broker bracket until durable partial exits are supported",
                                profilePrefix,symbol);
                            continue;
                        }
                        // Use live broker qty for full exits to prevent "insufficient qty" errors
                        // when internal tracker has drifted from actual broker position.
                        // Partial sizes are documented as "1/3, then 1/2 of REMAINING, then 1/2 of
                        // remaining" — so take the fraction of the LIVE quantity. The old
                        // position.quantity() * fraction used the original size, making the third
                        // partial ask for more shares than were left (rejected → queued for retry).
                        double qtyToExit = exitDecision.isPartial()
                            ? Math.min(qty, qty * exitDecision.quantity())
                            : qty;  // full exit: always use live broker qty

                        logger.info("{} 🎯 ENHANCED EXIT: {} - {}",
                            profilePrefix, symbol, exitDecision.reason());

                        Double stopThreshold = exitDecision.type() == ExitStrategyManager.ExitType.STOP_LOSS
                            ? (stopHit && !position.isStopLossHit(currentPrice)
                                        ? position.entryPrice() * (1 - config.getMaxLossPercent() / 100.0)
                                        : position.stopLoss()) : null;
                        var retryOwner = captureUrgentRetryOwner(symbol, qtyToExit);
                        try {
                            if (stopHit ? !prepareLocalStop(profilePrefix, symbol, qtyToExit, stopThreshold, verifiedClose)
                                    : !prepareReplacementExit(profilePrefix, symbol, stopThreshold)) {
                                continue;
                            }
                            // Use direct order for risk exits (bypass circuit breaker - critical protective exit)
                            submitRiskExit(symbol, qtyToExit, verifiedClose);
                            currentPrice = filledExitPrice(symbol, currentPrice);

                            if (exitDecision.isPartial()) {
                                logger.info("{} ✅ Partial exit executed: {} ({}% of position)",
                                    profilePrefix, symbol, String.format("%.1f", exitDecision.quantity() * 100));
                                // Bank the proceeds on the DB lot so closeTrade() prices only the remainder.
                                database.recordPartialExitFill(symbol, brokerName, qtyToExit, currentPrice);
                                updateDailyPnLFn.accept(profilePrefix, (currentPrice - entryPrice) * qtyToExit);
                                // Mark the partial exit level so it won't re-trigger next cycle
                                if (exitDecision.partialLevel() > 0) {
                                    var marked = position.markPartialExit(exitDecision.partialLevel());
                                    portfolio.setPosition(symbol, Optional.of(marked));
                                    database.updatePartialExits(symbol, brokerName, marked.partialExitsExecuted());
                                }
                                // The cancel above removed the native stop — re-arm it for what is left.
                                double protectStop = breakevenStopsActive.contains(symbol)
                                    ? Math.max(position.stopLoss(), entryPrice) : position.stopLoss();
                                placeStopForRemainder(profilePrefix, symbol, qty - qtyToExit, protectStop, currentPrice);
                            } else {
                                logger.info("{} ✅ Full exit executed: {}", profilePrefix, symbol);
                                double tradePnl = (currentPrice - entryPrice) * qty;
                                portfolio.setPosition(symbol, Optional.empty());
                                clearPositionTracking(symbol);
                                database.closeTrade(symbol, Instant.now(), currentPrice, tradePnl, brokerName, "strategy_exit");
                                updateDailyPnLFn.accept(profilePrefix, tradePnl);
                                // Set re-entry cooldown after full exit
                                riskGate.stopLossCooldowns().put(symbol, System.currentTimeMillis() + config.getStopLossCooldownMs());
                                // Record exit price if loss — require price improvement before re-entry
                                if (currentPrice < entryPrice) {
                                    riskGate.lastExitPrices().put(symbol, currentPrice);
                                    if (riskGate.postLossCooldown() != null) {
                                        riskGate.postLossCooldown().recordLoss(symbol, System.currentTimeMillis());
                                        riskGate.consecutiveStopLosses().put(symbol, riskGate.postLossCooldown().getConsecutiveLosses(symbol));
                                    } else {
                                        riskGate.consecutiveStopLosses().merge(symbol, 1, Integer::sum);
                                    }
                                } else {
                                    riskGate.consecutiveStopLosses().remove(symbol);
                                    if (riskGate.postLossCooldown() != null) riskGate.postLossCooldown().recordWin(symbol);
                                }
                                CircuitBreakerState cbExit = riskGate.circuitBreakers().get(brokerName);
                                if (cbExit != null) cbExit.recordTrade(tradePnl);
                            }

                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] %s EXIT: %s - %s",
                                    profile.name(),
                                    exitDecision.isPartial() ? "PARTIAL" : "FULL",
                                    symbol,
                                    exitDecision.reason()),
                                exitDecision.isPartial() ? "INFO" : "WARN"
                            );

                            // Mark FULL exits as pending to prevent duplicate sells in this and future
                            // cycles. Partial exits must not: the remainder is still an open position
                            // that needs its stop/target checks every cycle.
                            if (!exitDecision.isPartial()) {
                                riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                            }
                            continue;
                        } catch (PDTRejectedException e) {
                            riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + millisUntilMarketClose());
                            logger.warn("{} PDT rejected protective exit for {} — blocking until market close ({})",
                                profilePrefix, symbol, Instant.ofEpochMilli(riskGate.staticPdtBlockedUntil()));
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] ⛔ PDT LIMIT HIT: %s exit blocked — all sells paused until 4PM ET. Broker stop coverage requires separate verification.",
                                    profile.name(), symbol), "ERROR");
                            continue; // try remaining positions — non-day-trade sells may still succeed
                        } catch (Exception e) {
                            logger.error("{} Failed to place enhanced exit order for {}",
                                profilePrefix, symbol, e);
                            queueUrgentExit(new RiskGate.UrgentExit(brokerName, symbol, qtyToExit, exitDecision.reason(), System.currentTimeMillis(), stopThreshold, retryOwner));
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] ⚠️ EXIT FAILED, QUEUED FOR RETRY: %s (%s)",
                                    profile.name(), symbol, exitDecision.reason()),
                                "ERROR"
                            );
                            if (stopHit || stopThreshold != null) continue;
                        }
                    }
                    // ========== REGIME-AWARE EXIT / STOP TIGHTENING ==========
                    // If regime flips to WEAK_BEAR or STRONG_BEAR while holding a bullish position,
                    // tighten the stop to breakeven (profitable) or exit immediately (losing).
                    // Bearish ETFs (inverse funds) are excluded — they benefit from a falling market.
                    boolean isBearishEtf = profile.bearishSymbols().contains(symbol);
                    MarketRegime currentRegime = latestRegime.get();
                    boolean isInBearishRegime = currentRegime == MarketRegime.WEAK_BEAR
                        || currentRegime == MarketRegime.STRONG_BEAR;
                    if (!isBearishEtf && isInBearishRegime) {
                        double pnlPct = (currentPrice - entryPrice) / entryPrice * 100.0;
                        if (pnlPct > 0 && position.stopLoss() < entryPrice) {
                            double breakevenStop = com.trading.exits.AdaptiveExitEngine.bearishFloor(
                                    position.stopLoss(), entryPrice, currentPrice);
                            var tightened = new TradePosition(
                                position.symbol(), position.entryPrice(), position.quantity(),
                                breakevenStop, position.takeProfit(), position.entryTime(),
                                position.highestPrice(), position.partialExitsExecuted());
                            if (!preserveRaisedFloor(position, tightened)) {
                                complete = false;
                                continue;
                            }
                            logger.info("{} {} 📉 REGIME→BEARISH: tightened SL to breakeven ${} (+{}%)",
                                profilePrefix, symbol,
                                String.format("%.2f", tightened.stopLoss()),
                                String.format("%.2f", pnlPct));
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] 📉 %s stop tightened to breakeven — regime is %s",
                                    profile.name(), symbol, currentRegime.name()),
                                "WARN");
                        } else if (pnlPct <= -0.5) {
                            logger.warn("{} {} 📉 REGIME→BEARISH: exiting losing position ({}%)",
                                profilePrefix, symbol, String.format("%.2f", pnlPct));
                            TradingWebSocketHandler.broadcastActivity(
                                String.format("[%s] 📉 REGIME EXIT: %s (%.2f%%) — regime is %s",
                                    profile.name(), symbol, pnlPct, currentRegime.name()),
                                "WARN");
                            var retryOwner = captureUrgentRetryOwner(symbol, qty);
                            try {
                                cancelExistingOrders(profilePrefix, symbol);
                                submitRiskExit(symbol, qty, verifiedClose);
                            currentPrice = filledExitPrice(symbol, currentPrice);
                                double pnl = (currentPrice - entryPrice) * qty;
                                portfolio.setPosition(symbol, Optional.empty());
                                clearPositionTracking(symbol);
                                database.closeTrade(symbol, Instant.now(), currentPrice, pnl, brokerName, "regime_flip");
                                updateDailyPnLFn.accept(profilePrefix, pnl);
                                applyPostExitCooldown(symbol, currentPrice, pnl, profilePrefix, "REGIME_EXIT");
                                riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                            } catch (Exception e) {
                                logger.error("{} Failed regime exit for {}: {}", profilePrefix, symbol, e.getMessage());
                                queueUrgentExit(new RiskGate.UrgentExit(brokerName, symbol, qty, "regime-bearish", System.currentTimeMillis(), null, retryOwner));
                            }
                            continue;
                        }
                    }

                    continue; // Position handled by enhanced strategy
                }

                // Orphan/untracked-position recovery is MAIN's responsibility only.
                // EXPERIMENTAL positions not in its portfolio are either already closed
                // or managed by broker-side native stops.
                if (!profile.isMainProfile()) continue;

                // Settlement-lag guard: when a position is closed the broker may still report the
                // shares as held for up to ~15 minutes (T+0 settlement lag). Skip orphan registration
                // in that window to prevent phantom orphan → immediate force-close sequences.
                if (database.wasRecentlyClosed(symbol, brokerName, 15 * 60 * 1000L)) {
                    logger.info("{} {}: skipping orphan registration — trade closed within 15 min (settlement lag)",
                        profilePrefix, symbol);
                    continue;
                }

                // First sight of an untracked position: register it (with DB-persisted stops if available,
                // or freshly reconstructed tight stops otherwise) AND attempt a native broker stop. This
                // closes the META-incident hole where fractional fills + post-restart drift left positions
                // completely unprotected. Falls through to the loss-threshold safety net below.
                var existingDbRecord = Optional.ofNullable(openDbRecordsBySymbol.get(symbol));

                double recoveredStop;
                double recoveredTp;
                Instant recoveredEntryTime;
                if (existingDbRecord.isPresent()) {
                    var rec = existingDbRecord.get();
                    recoveredStop = rec.stopLoss();
                    recoveredTp = rec.takeProfit();
                    recoveredEntryTime = rec.entryTime();
                    logger.info("{} {}: untracked position — restored stops from DB (SL=${} TP=${})",
                        profilePrefix, symbol,
                        String.format("%.2f", recoveredStop), String.format("%.2f", recoveredTp));
                } else {
                    double profileSlFraction = Math.max(profile.stopLossPercent(), 1.0) / 100.0;
                    double profileTpFraction = Math.max(profile.takeProfitPercent(), 2.0) / 100.0;
                    double idealStop = Math.max(entryPrice * (1.0 - profileSlFraction), currentPrice * 0.985);
                    recoveredStop = Math.min(idealStop, currentPrice * 0.999);
                    recoveredTp = entryPrice * (1.0 + profileTpFraction);
                    recoveredEntryTime = Instant.now().minus(Duration.ofHours(24));
                    // A journaled BUY with unverified fill identity must not acquire
                    // an anonymous lot through the protective orphan fallback. Protection
                    // and loss monitoring still run below for the actual broker holding.
                    boolean journalUnknown = false;
                    if (client.hasDurableSellSafety()) {
                        try {
                            journalUnknown = database.getBrokerEntryIntent(brokerName,symbol)!=null;
                        } catch (RuntimeException unavailable) {
                            journalUnknown = true;
                        }
                    }
                    if (!journalUnknown) database.recordTrade(symbol, profile.strategyType(), profile.name(), brokerName,
                        recoveredEntryTime, entryPrice, qty, recoveredStop, recoveredTp);
                    logger.warn("{} {}: untracked position with no DB record — reconstructed SL=${} TP=${}",
                        profilePrefix, symbol,
                        String.format("%.2f", recoveredStop), String.format("%.2f", recoveredTp));
                }

                // A persisted trailing stop between cost and market is legitimate.
                // Never reset a valid raised floor merely because the lot is profitable.
                boolean savedTrail = existingDbRecord.isPresent() && recoveredStop >= entryPrice
                        && recoveredStop < currentPrice && recoveredStop < recoveredTp
                        && existingDbRecord.get().quantity() == qty
                        && existingDbRecord.get().entryPrice() == entryPrice;
                if (!savedTrail && recoveredStop >= entryPrice) {
                    double slFraction = Math.max(profile.stopLossPercent(), 1.0) / 100.0;
                    double corrected = entryPrice * (1.0 - slFraction);
                    logger.warn("{} {}: SL ${} was at or above entry ${} — clamped to ${}",
                        profilePrefix, symbol,
                        String.format("%.2f", recoveredStop), String.format("%.2f", entryPrice),
                        String.format("%.2f", corrected));
                    recoveredStop = corrected;
                }

                try {
                    verifyOrRecoverOrphanStop(symbol, qty, recoveredStop);
                } catch (RuntimeException unknown) {
                    // Still register and manage the position below. Never infer an empty book
                    // from an outage, or report protection from an acknowledgement alone.
                    logger.error("{} {}: orphan stop coverage unverified", profilePrefix, symbol, unknown);
                    TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] %s orphan stop coverage unverified", profile.name(), symbol), "ERROR");
                }

                int recoveredPartialMask = existingDbRecord.map(TradeDatabase.OpenTradeRecord::partialExitsExecuted).orElse(0);
                portfolio.setPosition(symbol,
                    Optional.of(new TradePosition(symbol, entryPrice, qty, recoveredStop, recoveredTp,
                        recoveredEntryTime, entryPrice, recoveredPartialMask)));

                // Loss-threshold safety net (also runs after registration as belt-and-suspenders).
                double lossPercent = ((currentPrice - entryPrice) / entryPrice) * 100;

                if (lossPercent <= -config.getMaxLossPercent()) {
                    logger.warn("{} ⚠️ MAX LOSS EXIT (untracked): {} down {}% (limit: -{}%)",
                        profilePrefix, symbol, String.format("%.2f", Math.abs(lossPercent)), String.format("%.1f", config.getMaxLossPercent()));

                    var retryOwner = captureUrgentRetryOwner(symbol, qty);
                    try {
                        requireUrgentExitReady(profilePrefix, symbol, qty, verifiedClose);
                        // Preserve the critical protective circuit-breaker bypass, not the deadline bypass.
                        if (client.hasDurableSellSafety()) client.placeUrgentSellBefore(symbol, qty, verifiedClose);
                        else client.placeOrderDirect(symbol, qty, "sell", "market", "day", null);
                            currentPrice = filledExitPrice(symbol, currentPrice);
                        double maxLossPnl = (currentPrice - entryPrice) * qty;
                        portfolio.setPosition(symbol, Optional.empty());
                        clearPositionTracking(symbol);
                        database.closeTrade(symbol, Instant.now(), currentPrice, maxLossPnl, brokerName, "max_loss");
                        updateDailyPnLFn.accept(profilePrefix, maxLossPnl);
                        // Set re-entry cooldown + per-symbol cooldown + circuit-breaker tracking.
                        applyPostExitCooldown(symbol, currentPrice, maxLossPnl, profilePrefix, "MAX_LOSS_UNTRACKED");
                        logger.info("{} ✅ Max loss exit order placed for untracked position {}",
                            profilePrefix, symbol);

                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] MAX LOSS EXIT (untracked): %s (%.2f%% loss)",
                                profile.name(), symbol, Math.abs(lossPercent)),
                            "WARN"
                        );
                    } catch (PDTRejectedException e) {
                        riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + millisUntilMarketClose());
                        logger.warn("{} PDT rejected max-loss exit for {} — blocking until market close",
                            profilePrefix, symbol);
                        return false;
                    } catch (Exception e) {
                        logger.error("{} Failed to place max loss exit order for {}",
                            profilePrefix, symbol, e);
                        queueUrgentExit(new RiskGate.UrgentExit(brokerName, symbol, qty,
                            String.format("max loss (%.1f%%)", Math.abs(lossPercent)), System.currentTimeMillis(), null, retryOwner));
                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] ⚠️ MAX LOSS EXIT FAILED, QUEUED FOR RETRY: %s",
                                profile.name(), symbol),
                            "ERROR"
                        );
                    }
                }
                } catch (Exception failedPosition) {
                    // One broken journal or quote must not skip the other risk checks.
                    complete = false;
                    logger.error("{} Risk check incomplete for a position; continuing with other positions",
                            profilePrefix, failedPosition);
                }
            }
            return complete;
        } catch (Exception e) {
            logger.error("{} Error checking all positions for risk exits", profilePrefix, e);
            return false;
        }
    }

    /**
     * Check ALL Alpaca positions for take-profit and stop-loss triggers.
     * CRITICAL: This ensures positions not in current target symbols are still monitored.
     * Only the MAIN profile should execute exits to avoid duplicate orders.
     */
    void checkAllPositionsForProfitTargets(String profilePrefix) {
        checkAllPositionsForProfitTargets(profilePrefix, null);
    }

    void checkAllPositionsForProfitTargets(String profilePrefix, Instant discretionaryDeadline) {
        boolean durable = client.hasDurableSellSafety();
        if (durable && (discretionaryDeadline == null || !Instant.now().isBefore(discretionaryDeadline)
                || !Double.isFinite(latestVix.getAsDouble()) || latestVix.getAsDouble() <= 0)) return;
        // PDT circuit breaker: skip sell attempts if Alpaca recently rejected with 403 PDT
        if (System.currentTimeMillis() < riskGate.staticPdtBlockedUntil()) {
            logger.debug("{} Skipping profit target checks — PDT blocked for {} more seconds",
                profilePrefix, (riskGate.staticPdtBlockedUntil() - System.currentTimeMillis()) / 1000);
            return;
        }

        try {
            var alpacaPositions = client.getPositions();
            // Non-MAIN profiles only process their own positions to avoid touching MAIN's.
            var ownedSymbols = profile.isMainProfile() ? null : portfolio.getAllPositions().keySet();
            logger.info("{} 🔍 Checking {} positions for take-profit/stop-loss", profilePrefix, alpacaPositions.size());

            for (var alpacaPos : alpacaPositions) {
                try {
                String symbol = alpacaPos.symbol();
                if (ownedSymbols != null && !ownedSymbols.contains(symbol)) continue;
                if (!alpacaPos.isConfirmedLong()) continue;
                double qty = alpacaPos.quantity();
                double marketValue = alpacaPos.marketValue();
                double entryPrice = alpacaPos.avgEntryPrice();

                // Guard against division by zero
                if (qty == 0) {
                    logger.debug("{} Skipping zero-quantity position: {}", profilePrefix, symbol);
                    continue;
                }

                if (entryPrice == 0) {
                    logger.warn("{} Skipping position with zero entry price: {}", profilePrefix, symbol);
                    continue;
                }

                // Skip dust positions (< $1 market value) to prevent order spam
                if (Math.abs(marketValue) < 1.0) {
                    logger.debug("{} Skipping dust position: {} (value=${})", profilePrefix, symbol, String.format("%.2f", marketValue));
                    continue;
                }

                // Skip symbols with pending exit orders to prevent duplicate sell/closeTrade calls
                // This fixes the bug where 49+ duplicate trade records were created for one position
                if (riskGate.pendingExitOrders().containsKey(brokerName + ":" + symbol)) {
                    logger.info("{} {} has pending exit order (placed at {}), skipping duplicate check",
                        profilePrefix, symbol,
                        Instant.ofEpochMilli(riskGate.pendingExitOrders().get(brokerName + ":" + symbol)));
                    continue;
                }

                // Calculate current price from market value
                double currentPrice = verifiedMark(alpacaPos);
                if (!Double.isFinite(currentPrice)) continue;

                // Calculate P&L percentage
                double pnlPercent = ((currentPrice - entryPrice) / entryPrice) * 100.0;

                // Urgent and pending durable amendments take precedence. Preserve
                // the exact linked stop rather than replacing it ahead of a TP attempt.
                if (durable && urgentOrProtectedExitOwnsSymbol(symbol)) continue;
                if (!durable) checkBreakevenStop(profilePrefix, symbol, entryPrice, pnlPercent, qty);

                // ========== PHASE 2 EXIT STRATEGIES ==========
                // Create temporary position for Phase 2 exit evaluation.
                // BUG FIX (2026-09-20): entryTime used to be hardcoded to "now minus 6 hours" for
                // every position regardless of how long it was actually held. evaluateEODProfitLock()
                // directly gates on holdTime.toHours() < minHours (default 4) — a constant 6h input
                // means that check always evaluates the same way regardless of the real position,
                // silently defeating its own per-position hold-time logic. Use the tracked position's
                // real entryTime when available (this profile's own portfolio); only fall back to an
                // estimate — logged, not silent — when the position is untracked here (e.g. owned by
                // a different profile check elsewhere), since no real entry time exists to read.
                Instant tempEntryTime = portfolio.getPosition(symbol)
                    .map(TradePosition::entryTime)
                    .orElseGet(() -> {
                        logger.debug("{} {}: no tracked entryTime for EOD profit-lock check — estimating 6h held",
                            profilePrefix, symbol);
                        return Instant.now().minus(Duration.ofHours(6));
                    });
                var riskManager = new RiskManager(latestEquity.getAsDouble() > 0 ? latestEquity.getAsDouble() : capital);
                var tempPosition = new TradePosition(
                    symbol,
                    entryPrice,
                    qty,
                    riskManager.calculateStopLoss(entryPrice),
                    riskManager.calculateTakeProfit(entryPrice),
                    tempEntryTime
                );

                // Check EOD Profit Lock (Feature #23)
                var eodDecision = phase2ExitStrategies.evaluateEODProfitLock(tempPosition, currentPrice);
                if (eodDecision.type() != ExitStrategyManager.ExitType.NONE
                        && (!durable || !eodDecision.isPartial())) {
                    logger.info("{} 🔒 EOD PROFIT LOCK: {} - {}", profilePrefix, symbol, eodDecision.reason());

                    try {
                        double exitQty = eodDecision.isPartial() ? eodDecision.quantity() : qty;
                        if (durable) {
                            if (exitQty != qty || !prepareLiveExit(profilePrefix, symbol, null, null, discretionaryDeadline)) continue;
                            client.placeEodSellBefore(symbol, exitQty, discretionaryDeadline);
                        } else {
                            cancelExistingOrders(profilePrefix, symbol);
                            client.placeOrder(symbol, exitQty, "sell", "market", "day", null);
                        }
                            currentPrice = filledExitPrice(symbol, currentPrice);

                        double pnlDollars = (currentPrice - entryPrice) * exitQty;
                        database.closeTrade(symbol, Instant.now(), currentPrice, pnlDollars, brokerName, "eod_profit_lock");
                        if (!eodDecision.isPartial()) {
                            portfolio.setPosition(symbol, Optional.empty());
                            clearPositionTracking(symbol);
                            riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());
                        }

                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] 🔒 EOD PROFIT LOCK: %s sold @ $%.2f (+%.2f%%, $%.2f)",
                                profile.name(), symbol, currentPrice, pnlPercent, pnlDollars),
                            "SUCCESS"
                        );

                        logger.info("{} ✅ EOD profit lock exit executed for {}", profilePrefix, symbol);
                        continue; // Skip other checks for this position
                    } catch (Exception e) {
                        logger.error("{} ❌ Failed to execute EOD profit lock for {}", profilePrefix, symbol, e);
                    }
                }

                // Get profile-specific targets — may be extended if trailing target is active.
                // VIX-scaled TP: low-VIX environments have narrower intraday ranges; the static
                // 1.5% target is rarely reachable at VIX=12 (typical WEAK_BULL). Use VIX*0.075
                // clamped to [0.60%, 1.50%] so the bot exits at realistic levels instead of
                // holding all day for a target the market never gives.
                double takeProfitPercent = config.getVixScaledTakeProfit(latestVix.getAsDouble());

                // When the multi-level trailing stop has locked in profit (stop > entry),
                // extend the TP ceiling to 2× VIX-scaled TP so the winner can keep running.
                // The trailing stop will eventually close it when momentum stalls.
                if (config.isTrailingTargetsEnabled()) {
                    double trailStop = trailingTargetManager.getCurrentStop(symbol);
                    if (trailStop > entryPrice) {
                        takeProfitPercent = config.getVixScaledTakeProfit(latestVix.getAsDouble()) * 2.0;
                    }
                }

                // Log P&L status for each position
                logger.info("{} {} P&L check: current=+{}% vs target=+{}% (entry=${}, now=${})",
                    profilePrefix, symbol, String.format("%.2f", pnlPercent),
                    String.format("%.1f", takeProfitPercent),
                    String.format("%.2f", entryPrice), String.format("%.2f", currentPrice));

                // Check for take-profit trigger
                if (pnlPercent >= takeProfitPercent) {
                    logger.info("{} {} TAKE PROFIT HIT: Entry=${}, Current=${}, P&L=+{}% (target: +{}%)",
                        profilePrefix, symbol, entryPrice, currentPrice,
                        String.format("%.2f", pnlPercent), String.format("%.1f", takeProfitPercent));

                    logger.info("{} Attempting to place SELL order for {} qty={}", profilePrefix, symbol, qty);

                    try {
                        // A native bracket is already the broker-side exit. Do not invoke
                        // cancellation/replacement SELL against held shares. Diagnose target
                        // mismatch explicitly; a TP acknowledgement is never a confirmed fill.
                        if (durable && handleProtectedProfitTarget(profilePrefix, symbol, qty,
                                entryPrice, takeProfitPercent, discretionaryDeadline)) continue;
                        // CRITICAL: Cancel any existing orders for this symbol first
                        // to free up held shares
                        logger.info("{} Canceling any existing orders for {} to free up shares", profilePrefix, symbol);
                        cancelExistingOrders(profilePrefix,symbol);

                        // Use smart order type for take-profit exits (limit is fine here).
                        // Real qty required — see handleSell()'s identical fix above for why the
                        // 10-arg (qty-defaulted-to-0) constructor silently disabled Rule 6b here too.
                        var tpCtx = new OrderContext(
                            symbol, "sell", currentPrice, latestEquity.getAsDouble(), latestVix.getAsDouble(), latestRegime.get(),
                            profile.strategyType(), true, false, false, qty
                        );
                        var tpDecision = orderTypeSelector.selectOrderType(tpCtx);

                        logger.info("{} Calling client.placeOrder({}, {}, sell, {}, {}, {})", profilePrefix, symbol, qty,
                            tpDecision.orderType(), tpDecision.timeInForce(), tpDecision.limitPrice());
                        client.placeOrder(symbol, qty, "sell", tpDecision.orderType(), tpDecision.timeInForce(), tpDecision.limitPrice());
                        double fillPrice = filledExitPrice(symbol, currentPrice);
                        TradingWebSocketHandler.broadcastOrderUpdate(
                            profile.name(), symbol, qty, "sell", tpDecision.orderType(), "filled", fillPrice);
                        logger.info("{} ✅ Order API call completed for {}", profilePrefix, symbol);

                        // Calculate actual P&L in dollars
                        double pnlDollars = (fillPrice - entryPrice) * qty;
                        double realizedPercent = (fillPrice - entryPrice) / entryPrice * 100.0;

                        // Record trade close
                        // Set cooldown BEFORE clearing position to close race window between
                        // MAIN and EXPERIMENTAL profiles (position cleared → cooldown set gap = re-buy risk)
                        applyPostExitCooldown(symbol, fillPrice, pnlDollars, profilePrefix, "take_profit");

                        database.closeTrade(symbol, Instant.now(), fillPrice, pnlDollars, brokerName, "take_profit");
                        portfolio.setPosition(symbol, Optional.empty());
                        clearPositionTracking(symbol);

                        // Mark as pending exit to prevent duplicate sell on next cycle
                        riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());

                        TradingWebSocketHandler.broadcastActivity(
                            String.format("[%s] ✅ TAKE PROFIT: %s sold @ $%.2f (%+.2f%%, P&L $%.2f)",
                                profile.name(), symbol, fillPrice, realizedPercent, pnlDollars),
                            pnlDollars < 0 ? "WARN" : "SUCCESS"
                        );

                        logger.info("{} ✅ Take profit exit order placed for {}", profilePrefix, symbol);
                    } catch (PDTRejectedException e) {
                        riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + millisUntilMarketClose());
                        logger.warn("{} PDT rejected by Alpaca for {} — blocking sell attempts until market close",
                            profilePrefix, symbol);
                        continue; // try remaining positions — non-day-trade sells may still succeed
                    } catch (Exception e) {
                        logger.error("{} ❌ FAILED to place take profit exit for {} - Exception: {}",
                            profilePrefix, symbol, e.getClass().getName(), e);
                        logger.error("{} Error message: {}", profilePrefix, e.getMessage());
                        // Stack trace logged at debug level to avoid log noise
                        logger.debug("{} Full stack trace:", profilePrefix, e);
                    }
                } else if (durable && Instant.now().isBefore(discretionaryDeadline)) {
                    checkBreakevenStop(profilePrefix, symbol, entryPrice, pnlPercent, qty);
                }
                // NOTE: Stop-loss exits are intentionally NOT checked here.
                // checkAllPositionsForRiskExits() handles stops via evaluateExit() → isStopLossHit()
                // using the position's stored ATR-based stop price. Adding a second flat-% stop here
                // creates two competing triggers with different thresholds — the flat % fires first
                // and overrides the ATR stop (ORCL Jul 10 2026: ATR stop -5% but flat 1% stop triggered
                // at -1.44%, taking a $2.58 loss that the ATR stop would have held through).
                } catch (Exception failedPosition) {
                    logger.error("{} Profit check incomplete for a position", profilePrefix, failedPosition);
                }
            }
        } catch (Exception e) {
            logger.error("{} Error checking positions for profit targets: {}", profilePrefix, e.getMessage(), e);
        }
    }

    private static java.math.BigDecimal profitFloor(double entryPrice, double targetPercent) {
        return java.math.BigDecimal.valueOf(entryPrice).multiply(
                java.math.BigDecimal.ONE.add(java.math.BigDecimal.valueOf(targetPercent).movePointLeft(2)))
                .setScale(2, java.math.RoundingMode.CEILING);
    }

    /** Negative gates include case aliases; exact ownership remains required for mutations. */
    private boolean urgentOrProtectedExitOwnsSymbol(String symbol) {
        return riskGate.urgentExitQueue().values().stream()
                    .anyMatch(exit -> brokerName.equalsIgnoreCase(exit.broker())
                            && symbol.equalsIgnoreCase(exit.symbol()))
                || database.hasPendingExitAmendment(brokerName, symbol)
                || database.hasUrgentExitIncidentForSymbol(brokerName, symbol);
    }

    /** True means the native path owns the exit, or the evidence forbids a discretionary SELL. */
    boolean handleProtectedProfitTarget(String prefix, String symbol, double qty, double entryPrice,
            double targetPercent, Instant deadline) {
        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
            if (deadline == null || !Instant.now().isBefore(deadline)
                    || urgentOrProtectedExitOwnsSymbol(symbol)) return true;
            var orders = client.getOpenOrders(symbol);
            if (orders == null || !orders.isArray()) return true;
            if (orders.isEmpty()) {
                // The durable generic SELL gateway deliberately converts LIMIT to
                // MARKET. It cannot guarantee a discretionary TP floor. Never
                // send such a SELL as a substitute for a missing linked bracket;
                // independent protective/urgent exit logic remains available.
                logger.warn("{} {} protected TP deferred: no linked native orders", prefix, symbol);
                return true;
            }
            var floor = profitFloor(entryPrice, targetPercent);
            var state = ProtectedExitAmendment.observeProfitTarget(orders, symbol, qty, floor);
            logger.info("{} {} TP broker order state: {}", prefix, symbol, state);
            if (state == ProtectedExitAmendment.NativeTargetObservation.TARGET_ABOVE_STRATEGY) {
                var outcome = ProtectedExitAmendment.requestProfitTarget(client, database, brokerName,
                        symbol, qty, orders, deadline, floor);
                logger.info("{} {} protected TP outcome: {}; not a broker fill", prefix, symbol, outcome);
            }
            return true;
        }
    }

    /**
     * Check and apply breakeven stop: move stop loss to entry price when position reaches trigger profit.
     * Preserve the bracket. A successful PATCH alone cannot prove coverage.
     * Subsequent cycles still audit the price and remaining quantity.
     */
    void checkBreakevenStop(String profilePrefix, String symbol, double entryPrice, double pnlPercent, double qty) {
        if (!config.isBreakevenStopEnabled()) {
            return;
        }
        if (breakevenStopsActive.contains(symbol)) {
            return; // Already placed — don't cancel+replace every cycle
        }

        double triggerPercent = config.getBreakevenTriggerPercent();
        // Only the optional move to entry is delayed. Neither a raised stop nor a
        // signal, risk or end-of-day exit is changed by this per-lot policy.
        if (pnlPercent>=triggerPercent && pnlPercent<.5 && client.hasDurableSellSafety()
                && com.trading.strategy.EtfEconomics.inUniverse(symbol)) {
            var tracked=portfolio.getPosition(symbol).orElse(null);
            if (tracked!=null && tracked.stopLoss()<entryPrice
                    && database.fastEtfEntry(brokerName,symbol,tracked.entryTime(),entryPrice,qty))
                triggerPercent=.5;
        }

        if (pnlPercent >= triggerPercent) {
            logger.info("{} Breakeven stop triggered for {} at +{}% (trigger: +{}%)",
                profilePrefix, symbol, String.format("%.2f", pnlPercent), triggerPercent);

            try {
                double floor = entryPrice;
                if (client.hasDurableSellSafety()) {
                    var tracked = portfolio.getPosition(symbol).orElse(null);
                    if (tracked == null || tracked.quantity() != qty || tracked.entryPrice() != entryPrice) return;
                    floor = Math.max(tracked.stopLoss(), entryPrice);
                    if (floor > tracked.stopLoss()) {
                        var raised = new TradePosition(symbol, entryPrice, qty, floor, tracked.takeProfit(),
                                tracked.entryTime(), tracked.highestPrice(), tracked.partialExitsExecuted());
                        if (!preserveRaisedFloor(tracked, raised)) return;
                } else if (pendingFloor.containsKey(symbol) && !persistFloor(tracked, tracked)) {
                    return;
                    }
                }
                raiseBrokerStop(symbol, floor, qty);
                breakevenStopsActive.add(symbol);

                logger.info("{} ✅ Breakeven stop verified for {} at ${} (entry price)",
                    profilePrefix, symbol, String.format("%.2f", entryPrice));

                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] 🛡️ BREAKEVEN STOP: %s protected at entry $%.2f",
                        profile.name(), symbol, entryPrice),
                    "INFO"
                );
            } catch (Exception e) {
                logger.error("{} Failed to set breakeven stop for {}: {}",
                    profilePrefix, symbol, e.getMessage());
            }
        }
    }

    /** Capture ownership only at a fresh strategy attempt, before any broker mutation. */
    private TradeDatabase.UrgentRetryOwner captureUrgentRetryOwner(String symbol, double qty) {
        if (!client.hasDurableSellSafety()) return null;
        try {
            return database.captureUrgentRetryOwner(brokerName, symbol, qty);
        } catch (RuntimeException unavailable) {
            // Still allow normal risk logic to attempt its original guarded
            // operation; a later retry without ownership is visibility-only.
            logger.warn("Cannot identify original urgent retry lot; no automatic retry permitted", unavailable);
            return null;
        }
    }

    /**
     * Record the failure before publishing its retry to the in-process queue.
     * A restart between this write and the first drain must not lose the incident.
     * The journal is evidence for entry blocking/reconciliation only, never
     * permission to execute a historical symbol-only SELL after restart.
     */
    void queueUrgentExit(RiskGate.UrgentExit exit) {
        try {
            if (client.hasDurableSellSafety()) {
                database.rememberUrgentExit(exit.broker(), exit.symbol(), exit.firstFailedAt(), exit.reason());
            }
        } finally {
            // Retain the running process's retry even if durable persistence failed;
            // propagate the failure and fail closed on an unjournaled queue entry.
            String key = RiskGate.urgentKey(exit.broker(), exit.symbol());
            if (client.hasDurableSellSafety()) {
                // Do not rebind an unresolved queued operation to a newer lot or
                // upgrade a legacy unowned queue from its symbol alone.
                riskGate.urgentExitQueue().putIfAbsent(key, exit);
            } else {
                riskGate.urgentExitQueue().put(key, exit);
            }
        }
    }

    private boolean journalChecked;

    /** Restore operator visibility without selling a newly acquired position based on a stale symbol. */
    void reportOutstandingUrgentExits(String profilePrefix) {
        if (journalChecked || !profile.isMainProfile() || !client.hasDurableSellSafety()) return;
        for (var incident : database.unresolvedUrgentExits(brokerName)) {
            String message = profilePrefix + " " + incident.symbol()
                    + ": unresolved urgent exit from a prior process; reconcile broker position, orders and fills";
            logger.error("{}", message);
            TradingWebSocketHandler.broadcastActivity(message, "ERROR");
        }
        journalChecked = true;
    }

    /** Run after managing existing positions. Unreadable evidence must block fresh exposure. */
    boolean urgentIncidentBlocksEntries(String profilePrefix) {
        urgentIncidentReason = "URGENT_STATE_UNKNOWN";
        if (!client.hasDurableSellSafety()) return false;
        try {
            var incidents = database.unresolvedUrgentExits(brokerName);
            // A transient SQLite write failure can leave a local retry without its
            // durable incident even if reads still work. Never interpret that as
            // a clear urgent state or admit new exposure.
            boolean unjournaledRetry = riskGate.urgentExitQueue().values().stream()
                    .filter(exit -> brokerName.equals(exit.broker()))
                    .anyMatch(exit -> incidents.stream().noneMatch(incident ->
                            exit.symbol().equalsIgnoreCase(incident.symbol())));
            if (unjournaledRetry) return true;
            if (incidents.isEmpty()) return false;
            var positions = client.getPositions();
            if (positions == null) throw new IllegalStateException("Broker positions unavailable");
            boolean unresolved = false;
            for (var incident : incidents) {
                String symbol = incident.symbol();
                var intent = database.getBrokerExitIntent(brokerName, symbol);
                boolean held = positions.stream().anyMatch(p -> symbol.equalsIgnoreCase(p.symbol()));
                var orders = client.getOpenOrders(symbol);
                // Fixed codes only: never put a symbol, order ID or exception text in public telemetry.
                String reason = null;
                if (intent != null && !"CONSUMED".equals(intent.state())) reason = "URGENT_SELL_INTENT_PENDING";
                else if (database.hasPendingExitAmendment(brokerName, symbol)) reason = "URGENT_AMENDMENT_PENDING";
                else if (orders == null || !orders.isArray()) reason = "URGENT_ORDERS_UNKNOWN";
                else if (!orders.isEmpty()) reason = "URGENT_ORDERS_UNRESOLVED";
                else if (held) reason = "URGENT_POSITION_HELD";
                else {
                    var entry = database.getBrokerEntryIntent(brokerName, symbol);
                    var entryOrder = entry == null ? null : client.getOrderByClientOrderId(entry.clientOrderId());
                    if (entry != null && TerminalPartialSettlement.requiresExactPartialProof(entryOrder)) {
                        // An old retry must not survive removal of its incident.
                        if (riskGate.urgentExitQueue().containsKey(RiskGate.urgentKey(brokerName, symbol))
                                || !TerminalPartialSettlement.resolve(database, client, entry, incident))
                            reason = "URGENT_ENTRY_INTENT_UNRESOLVED";
                    } else if (!entryIntentIsTerminal(symbol, entry, entryOrder)) {
                        reason = "URGENT_ENTRY_INTENT_UNRESOLVED";
                    } else if (!database.resolveUrgentExit(incident)) {
                        var current = database.unresolvedUrgentExits(brokerName);
                        reason = incident.generation() == null || incident.generation().isBlank()
                                ? "URGENT_STATE_UNKNOWN"
                                : current.contains(incident) ? "URGENT_LOCAL_HISTORY_UNRESOLVED"
                                                            : "URGENT_JOURNAL_CHANGED";
                    }
                }
                if (reason != null) {
                    if (!unresolved) urgentIncidentReason = reason;
                    unresolved = true;
                }
            }
            return unresolved;
        } catch (RuntimeException unavailable) {
            urgentIncidentReason = "URGENT_STATE_UNKNOWN";
            logger.error("{} Cannot verify unresolved urgent exits; new entries blocked", profilePrefix, unavailable);
            return true;
        }
    }

    private boolean entryIntentIsTerminal(String symbol, TradeDatabase.BrokerEntryIntent intent,
                                          com.fasterxml.jackson.databind.JsonNode order) {
        if (intent == null) return true;
        if (order == null || !intent.clientOrderId().equals(order.path("client_order_id").asText())
                || !symbol.equalsIgnoreCase(order.path("symbol").asText())
                || !"buy".equalsIgnoreCase(order.path("side").asText())) return false;
        if (isTerminalCancelWithoutFill(order)) return true;
        double filled = order.path("filled_qty").asDouble(Double.NaN);
        return "filled".equals(order.path("status").asText())
                && Double.isFinite(filled) && filled > 0 && filled == intent.intendedQty();
    }

    /**
     * Retry protective exits that failed in a previous cycle (e.g., Alpaca API was down).
     * Called every cycle so failed exits are retried every ~10 seconds until they succeed.
     * Only MAIN profile drains the queue to avoid duplicate orders.
     */
    void drainUrgentExitQueue(String profilePrefix) {
        drainUrgentExitQueue(profilePrefix, null);
    }

    void drainUrgentExitQueue(String profilePrefix, Instant verifiedClose) {
        if (client.hasDurableSellSafety()
                && (verifiedClose == null || !Instant.now().isBefore(verifiedClose))) return;
        // Only MAIN profile drains — prevents both profiles from placing duplicate exit orders
        // for the same symbol when both dequeue the same UrgentExit entry concurrently.
        if (!profile.isMainProfile()) return;
        if (System.currentTimeMillis() < riskGate.staticPdtBlockedUntil()) return;

        for (String key : new java.util.HashSet<>(riskGate.urgentExitQueue().keySet())) {
            RiskGate.UrgentExit exit = riskGate.urgentExitQueue().get(key);
            if (exit == null) continue;
            // Only drain entries owned by THIS broker so multi-broker setups don't cross-fire.
            if (!brokerName.equals(exit.broker())) continue;
            String symbol = exit.symbol();

            long minsWaiting = (System.currentTimeMillis() - exit.firstFailedAt()) / 60000;
            logger.warn("{} 🔄 URGENT EXIT RETRY: {} qty={} reason='{}' ({}m since first fail)",
                profilePrefix, symbol, String.format("%.4f", exit.quantity()), exit.reason(), minsWaiting);

            try (var scope = client.hasDurableSellSafety()
                    ? java.util.Objects.requireNonNull(client.beginMutationScope(), "Missing urgent retry mutation scope") : null) {
                if (client.hasDurableSellSafety()) {
                    database.rememberUrgentExit(brokerName, symbol, exit.firstFailedAt(), exit.reason());
                }
                // Check if position still exists — native stop may have already filled it.
                // For durable retries compare the live quantity with the original
                // full-lot token; changes require reconciliation, not resizing.
                // Only legacy non-durable simulation retains live-qty resizing.
                var positions = client.getPositions();
                if (positions == null) throw new IllegalStateException("Urgent position inventory unavailable");
                var matching = positions.stream().filter(p -> client.hasDurableSellSafety()
                        ? p.symbol().equalsIgnoreCase(symbol) : p.symbol().equals(symbol)).toList();
                if (client.hasDurableSellSafety() && matching.size() > 1) {
                    throw new IllegalStateException("Urgent retry position identity unknown");
                }
                var livePos = matching.stream().findFirst();
                if (livePos.isEmpty()) {
                    if (client.hasDurableSellSafety()) {
                        var orders = client.getOpenOrders(symbol);
                        if (orders == null || !orders.isArray() || !orders.isEmpty()) {
                            throw new IllegalStateException("Flat verification incomplete; inspect open orders");
                        }
                        // Entry gate also requires resolved durable SELL evidence before clearing the incident.
                    }
                    riskGate.urgentExitQueue().remove(key, exit);
                    logger.info("{} Urgent exit cleared: {} position no longer on broker", profilePrefix, symbol);
                    continue;
                }
                if (!livePos.get().isConfirmedLong()) {
                    throw new IllegalStateException("Urgent SELL blocked: broker position is not long");
                }
                double liveQty = livePos.get().quantity();
                double exitPrice;
                double exitPnl;
                if (client.hasDurableSellSafety()) {
                    var owner = exit.owner();
                    if (owner == null || owner.quantity() != exit.quantity() || owner.quantity() != liveQty) {
                        throw new IllegalStateException("Urgent retry has no proven original full-lot ownership");
                    }
                    synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
                        if (riskGate.urgentExitQueue().get(key) != exit) continue;
                        if (!prepareLiveExit(profilePrefix, symbol, exit.strategyStop(), owner.quantity(), verifiedClose, owner)) continue;
                        var fill = client.placeOwnedUrgentSellBefore(symbol, owner.quantity(), verifiedClose, owner);
                        exitPrice = fill.price();
                        exitPnl = (exitPrice - livePos.get().avgEntryPrice()) * owner.quantity();
                        if (!database.closeOwnedUrgentExit(brokerName, symbol, fill.clientOrderId(), owner,
                                fill.filledAt(), exitPrice)) {
                            throw new IllegalStateException("Urgent retry fill awaits exact lot reconciliation");
                        }
                    }
                } else {
                    if (Math.abs(liveQty - exit.quantity()) > 0.001) {
                        logger.warn("{} Urgent exit qty mismatch for {}: internal={} broker={} — using broker qty",
                            profilePrefix, symbol, String.format("%.4f", exit.quantity()), String.format("%.4f", liveQty));
                    }
                    if (!prepareReplacementExit(profilePrefix, symbol, exit.strategyStop())) continue;
                    client.placeOrderDirect(symbol, liveQty, "sell", "market", "day", null);
                    exitPrice = filledExitPrice(symbol,Math.abs(livePos.get().marketValue()/liveQty));
                    exitPnl = (exitPrice-livePos.get().avgEntryPrice())*liveQty;
                    database.closeTrade(symbol,Instant.now(),exitPrice,exitPnl,brokerName,"urgent_exit");
                }
                updateDailyPnLFn.accept(profilePrefix,exitPnl);
                applyPostExitCooldown(symbol,exitPrice,exitPnl,profilePrefix,"URGENT_EXIT");
                portfolio.setPosition(symbol,Optional.empty());
                clearPositionTracking(symbol);
                // The entry gate clears the journal only after flat, clean orders and intent evidence.

                riskGate.urgentExitQueue().remove(key, exit);
                riskGate.pendingExitOrders().put(brokerName + ":" + symbol, System.currentTimeMillis());

                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ✅ URGENT EXIT SUCCEEDED: %s after %dm delay (%s)",
                        profile.name(), symbol, minsWaiting, exit.reason()),
                    "WARN"
                );
                logger.info("{} ✅ Urgent exit succeeded for {} after {}m", profilePrefix, symbol, minsWaiting);

            } catch (PDTRejectedException e) {
                riskGate.setStaticPdtBlockedUntil(System.currentTimeMillis() + millisUntilMarketClose());
                logger.warn("{} PDT rejected urgent exit for {} — blocking until market close. Verify broker-side protection.",
                    profilePrefix, symbol);
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⛔ PDT LIMIT: Urgent exit for %s blocked — verify broker position and active stop.",
                        profile.name(), symbol), "ERROR");
                break;
            } catch (Exception e) {
                logger.warn("{} Urgent exit retry still failing for {}: {}", profilePrefix, symbol, e.getMessage());
                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] ⚠️ URGENT EXIT RETRY FAILED: %s (%dm waiting, will retry) — %s",
                        profile.name(), symbol, minsWaiting, e.getMessage()),
                    "ERROR"
                );
            }
        }
    }

    /**
     * Clean up excess positions when over limit.
     * Closes the weakest (most losing) positions first.
     */
    void cleanupExcessPositions(String profilePrefix) throws Exception {
        cleanupExcessPositions(profilePrefix, null);
    }

    void cleanupExcessPositions(String profilePrefix, Instant verifiedClose) throws Exception {
        int maxPositions = config.getMaxPositionsAtOnce();
        int currentPositions = portfolio.getActivePositionCount();

        if (currentPositions <= maxPositions) {
            return; // No cleanup needed
        }

        logger.warn("{} 🧹 Cleanup: {} positions, max is {}",
            profilePrefix, currentPositions, maxPositions);

        // Get all positions sorted by P&L (worst first)
        var positions = client.getPositions();
        var sortedPositions = positions.stream()
            .filter(com.trading.api.model.Position::isConfirmedLong)
            .sorted((a, b) -> Double.compare(
                a.unrealizedPL(),
                b.unrealizedPL()
            ))
            .toList();

        // Close worst positions until we're at limit
        int toClose = currentPositions - maxPositions;
        for (int i = 0; i < toClose && i < sortedPositions.size(); i++) {
            var pos = sortedPositions.get(i);
            String symbol = pos.symbol();
            double qty = pos.quantity();
            double pnl = pos.unrealizedPL();

            // Guard against zero quantity
            if (qty == 0) {
                logger.debug("{} Skipping zero-quantity position during cleanup: {}", profilePrefix, symbol);
                continue;
            }

            logger.info("{} 🧹 Closing weakest position: {} (P&L: ${})",
                profilePrefix, symbol, String.format("%.2f", pnl));

            try {
                cancelExistingOrders(profilePrefix, symbol);
                submitDiscretionaryExit(symbol, qty, verifiedClose);
                double currentPrice=filledExitPrice(symbol,Math.abs(pos.marketValue()/qty));
                pnl=(currentPrice-pos.avgEntryPrice())*qty;
                portfolio.setPosition(symbol, Optional.empty());
                clearPositionTracking(symbol);

                TradingWebSocketHandler.broadcastActivity(
                    String.format("[%s] 🧹 CLEANUP: Closed %s (P&L: $%.2f) - reducing to %d positions",
                        profile.name(), symbol, pnl, maxPositions),
                    "INFO"
                );

                // Record trade close and update daily risk tracking
                database.closeTrade(symbol, Instant.now(), currentPrice, pnl, brokerName, "max_positions_cleanup");
                updateDailyPnLFn.accept(profilePrefix, pnl);
                CircuitBreakerState cb = riskGate.circuitBreakers().get(brokerName);
                if (cb != null) cb.recordTrade(pnl);

            } catch (Exception e) {
                logger.error("{} Failed to close {} during cleanup", profilePrefix, symbol, e);
            }
        }
    }

    /**
     * Check if it's time for end-of-day exit and close all positions.
     * Only MAIN profile executes this to avoid duplicate orders.
     */
    void checkAndExecuteEodExit(String profilePrefix) {
        // Only MAIN profile should execute EOD exits
        if (!profile.isMainProfile()) {
            return;
        }

        try {
            // Get current time in ET timezone
            var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"));
            var today = now.toLocalDate();
            var currentTime = now.toLocalTime();

            // Parse EOD exit time from config (e.g., "15:30")
            var eodTimeStr = config.getEodExitTime();
            var eodTime = java.time.LocalTime.parse(eodTimeStr);

            // Fire once per day, as soon as currentTime passes eodTime.
            // Previous approach used a ±1-minute window which caused every 10-second cycle to
            // cancel-then-replace the sell order before it could fill (self-cancelling loop).
            if (currentTime.isBefore(eodTime)) {
                return; // not yet time
            }
            if (eodExitExecutedDate != null && eodExitExecutedDate.equals(today)) {
                return; // legacy caller; regular-session scheduler rechecks for late fills
            }
            checkAndExecuteEodExit(profilePrefix, today, null);
        } catch (Exception e) {
            logger.error("{} Error during EOD exit check: {}", profilePrefix, e.getMessage(), e);
        }
    }

    /** The regular-session scheduler supplies the verified session date and actual close instant. */
    String checkAndExecuteEodExit(String profilePrefix, LocalDate today, Instant close) {
        if (!profile.isMainProfile()) return "EOD_UNKNOWN";
        try {
            requireBeforeClose(close);
            var positions = client.getPositions();
            if (positions == null) return "EOD_UNKNOWN";

            if (positions.isEmpty()) {
                requireFlatEodOrderBook();
                if (client.hasDurableSellSafety() && (urgentIncidentBlocksEntries(profilePrefix)
                        || database.hasUnresolvedBrokerIntents(brokerName))) return "EOD_UNRESOLVED";
                eodExitExecutedDate = today;
                logger.info("{} No positions to close for EOD", profilePrefix);
                return "EOD_COMPLETE";
            }
            // A previously flat account can receive a late fill. Do not trust a once-per-day latch.
            eodExitExecutedDate = null;

            logger.warn("{} 🔴 Closing {} position(s) for end of day", profilePrefix, positions.size());

            // Close each position
            for (var position : positions) {
                String symbol = position.symbol();
                if (!position.isConfirmedLong()) continue;
                double qty = position.quantity();
                double marketValue = position.marketValue();
                double entryPrice = position.avgEntryPrice();

                if (qty == 0 || entryPrice == 0) {
                    logger.debug("{} Skipping invalid position during EOD exit: {} (qty={}, entry={})",
                        profilePrefix, symbol, qty, entryPrice);
                    continue;
                }

                double currentPrice = Math.abs(marketValue / qty);
                double pnl = (currentPrice - entryPrice) * qty;
                double pnlPercent = ((currentPrice - entryPrice) / entryPrice) * 100;

                // No overnight carries — close everything at EOD every day.

                logger.warn("{} 📊 EOD EXIT: {} - Qty: {}, Entry: ${}, Current: ${}, P&L: ${} ({}%)",
                    profilePrefix, symbol, qty, entryPrice, currentPrice, pnl, String.format("%.2f", pnlPercent));

                boolean durable = client.hasDurableSellSafety();
                try (var scope = durable
                        ? java.util.Objects.requireNonNull(client.beginMutationScope(), "Missing EOD mutation scope") : null) {
                    if (durable) {
                        if (close == null) throw new IllegalStateException("Verified regular-session deadline unavailable");
                        synchronized (ProtectedExitAmendment.mutationLock(brokerName, symbol)) {
                            requireBeforeClose(close);
                            // A broker full-position SELL is not permission to
                            // close an arbitrary current or replacement local lot.
                            var owner = database.captureUrgentRetryOwner(brokerName, symbol, qty);
                            if (owner == null) {
                                database.rememberUrgentExit(brokerName, symbol, System.currentTimeMillis(),
                                        "EOD full lot ownership unavailable");
                                throw new IllegalStateException("EOD full lot ownership unavailable");
                            }
                            if (!prepareLiveExitLocked(profilePrefix, symbol, null, qty, close, owner)) {
                                // A protective amendment is an attempt, not an exit fill.
                                // The urgent journal remains until broker reconciliation.
                                continue;
                            }
                            requireBeforeClose(close);
                            logger.warn("{} 🔴 EOD SELL: {} - {} shares @ market", profilePrefix, symbol, qty);
                            var fill = client.placeOwnedEodSellBefore(symbol, qty, close, owner);
                            // Book exactly one consumed fill against the original
                            // lot while mutation admission remains held.
                            if (!database.closeOwnedEodExit(brokerName, symbol, fill.clientOrderId(), owner,
                                    fill.filledAt(), fill.price())) {
                                throw new IllegalStateException("EOD fill awaits exact lot reconciliation");
                            }
                            currentPrice = fill.price();
                        }
                    } else {
                        requireUrgentExitReady(profilePrefix, symbol, qty, close);
                        requireBeforeClose(close);
                        logger.warn("{} 🔴 EOD SELL: {} - {} shares @ market", profilePrefix, symbol, qty);
                        client.placeOrder(symbol, qty, "sell", "market", "day", null);
                        currentPrice = filledExitPrice(symbol, currentPrice);
                        database.closeTrade(symbol, Instant.now(), currentPrice, (currentPrice-entryPrice)*qty,
                                brokerName, "eod_cleanup");
                    }
                    pnl = (currentPrice-entryPrice)*qty;
                    pnlPercent = ((currentPrice-entryPrice)/entryPrice)*100;
                    TradingWebSocketHandler.broadcastOrderUpdate(
                        profile.name(), symbol, qty, "sell", "market", "filled", currentPrice);
                    portfolio.setPosition(symbol, Optional.empty());
                    clearPositionTracking(symbol);

                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] EOD EXIT: %s - Closed %.3f shares | P&L: $%.2f (%.2f%%)",
                            profile.name(), symbol, qty, pnl, pnlPercent),
                        pnl >= 0 ? "SUCCESS" : "WARNING"
                    );
                    logger.warn("{} ✅ EOD EXIT completed for {}", profilePrefix, symbol);

                } catch (Exception e) {
                    logger.error("{} ❌ Failed to execute EOD exit for {}: {}",
                        profilePrefix, symbol, e.getMessage(), e);
                    TradingWebSocketHandler.broadcastActivity(
                        String.format("[%s] EOD EXIT FAILED: %s - %s",
                            profile.name(), symbol, e.getMessage()),
                        "ERROR"
                    );
                }
            }

            // Mark EOD exit done only if all positions are confirmed closed.
            // If any sell failed, eodExitExecutedDate stays null → retries every 10s
            // until market closes at 16:00 (30-minute retry window).
            var remaining = client.getPositions();
            if (remaining == null) return "EOD_UNKNOWN";
            if (remaining.isEmpty()) {
                requireFlatEodOrderBook();
                if (client.hasDurableSellSafety() && (urgentIncidentBlocksEntries(profilePrefix)
                        || database.hasUnresolvedBrokerIntents(brokerName))) return "EOD_UNRESOLVED";
                eodExitExecutedDate = today;
                logger.warn("{} ✅ END OF DAY EXIT COMPLETE - All positions closed", profilePrefix);
                // Write daily summary to DB and send push notification (async, non-blocking).
                String eodRegime = latestRegime.get() != null ? latestRegime.get().name() : "UNKNOWN";
                double eodVix = latestVix.getAsDouble();
                String eodDate = today.toString();
                Thread.ofVirtual().name("eod-summary").start(() -> {
                    try {
                        var counts = database.getTodayTradeCounts();
                        double netPnl = database.getTodayPnL();
                        int blocked = database.getTodayBlockedCount();
                        database.saveDailySummary(eodDate, counts[0], counts[1], counts[2],
                            netPnl, eodRegime, eodVix, blocked);
                        // ntfy.sh push notification — set NTFY_TOPIC env var to enable.
                        String ntfyTopic = System.getenv("NTFY_TOPIC");
                        if (ntfyTopic != null && !ntfyTopic.isBlank()) {
                            String msg = String.format(
                                "[%s] EOD %s: %d trades (%d✓ %d✗) P&L $%.2f | regime=%s blocked=%d",
                                profile.name(), eodDate, counts[0], counts[1], counts[2],
                                netPnl, eodRegime, blocked);
                            try {
                                var req = java.net.http.HttpRequest.newBuilder()
                                    .uri(java.net.URI.create("https://ntfy.sh/" + ntfyTopic))
                                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(msg))
                                    .header("Title", "Trading Bot EOD")
                                    .header("Priority", netPnl >= 0 ? "default" : "high")
                                    .build();
                                java.net.http.HttpClient.newHttpClient()
                                    .send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                                logger.info("[DAILY_SUMMARY] ntfy push sent: {}", msg);
                            } catch (Exception ntfyEx) {
                                logger.warn("ntfy push failed: {}", ntfyEx.getMessage());
                            }
                        }
                    } catch (Exception ex) {
                        logger.warn("EOD summary thread failed: {}", ex.getMessage());
                    }
                });

                // Run end-of-session Claude review after all exits are confirmed complete.
                // Async — non-blocking so EOD latency is unaffected.
                String claudeApiKey = System.getenv("CLAUDE_API_KEY");
                if (claudeApiKey != null && !claudeApiKey.isBlank()) {
                    String regimeName = latestRegime.get() != null ? latestRegime.get().name() : "UNKNOWN";
                    double vix = latestVix.getAsDouble();
                    Thread.ofVirtual().name("claude-eod-review").start(() -> {
                        try {
                            var reviewer = new com.trading.ai.ClaudeSessionReviewer(database, claudeApiKey, configSelfHealer);
                            reviewer.runEndOfSessionReview(regimeName, vix);
                        } catch (Exception ex) {
                            logger.warn("EOD Claude review thread failed: {}", ex.getMessage());
                        }
                    });
                }
                return "EOD_COMPLETE";
            } else {
                logger.error("{} ⚠️ EOD EXIT INCOMPLETE - {} position(s) failed to close, will retry",
                    profilePrefix, remaining.size());
                return "EOD_UNRESOLVED";
            }

        } catch (Exception e) {
            logger.error("{} Error during EOD exit check: {}", profilePrefix, e.getMessage(), e);
            return "EOD_UNKNOWN";
        }
    }

    /**
     * Returns milliseconds until the PDT day-trade count resets.
     * - During market hours (before 4PM ET): block until today's close.
     * - After market close: block only until next market OPEN (9:30 AM ET next weekday).
     *   This prevents the block from lasting an entire extra trading day when a PDT
     *   rejection occurs after hours (e.g. during an urgent-exit retry loop post-deploy).
     *
     * Package-private (not private) — the one remaining PDT-catch site still on ProfileManager
     * (in the per-symbol target-scanning loop) calls this via the exitEvaluator field too, so
     * both sides compute the same "how long to block sells" value.
     */
    long millisUntilMarketClose() {
        var NY = java.time.ZoneId.of("America/New_York");
        var now = java.time.ZonedDateTime.now(NY);
        var closeToday = now.toLocalDate().atTime(16, 0).atZone(NY);
        if (now.isBefore(closeToday)) {
            return Duration.between(now, closeToday).toMillis();
        }
        var nextOpen = closeToday.toLocalDate().plusDays(1).atTime(9, 30).atZone(NY);
        while (nextOpen.getDayOfWeek() == java.time.DayOfWeek.SATURDAY ||
               nextOpen.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            nextOpen = nextOpen.plusDays(1);
        }
        return Duration.between(now, nextOpen).toMillis();
    }
}
