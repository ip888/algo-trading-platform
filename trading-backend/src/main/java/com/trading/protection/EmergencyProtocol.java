package com.trading.protection;

import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles emergency actions when the system detects a critical failure.
 * A panic latches the entry gate and requests tracked exits where the broker book is clear.
 * 
 * Alpaca (stocks) only.
 * 
 * CRITICAL: Uses direct AlpacaClient (bypasses circuit breaker) for emergency operations.
 * This ensures panic sells go through even when circuit breaker is open.
 * 
 * Modern design:
 * - Uses AtomicBoolean for lock-free triggered state
 * - compareAndSet for atomic check-and-set operation
 * - No synchronized keyword needed
 */
public class EmergencyProtocol {
    private static final Logger logger = LoggerFactory.getLogger(EmergencyProtocol.class);
    
    private final ResilientBrokerClient resilientClient;
    private final BrokerClient directClient; // For emergency bypass
    
    // Modern: AtomicBoolean for lock-free state management
    private final AtomicBoolean triggered = new AtomicBoolean(false);
    
    // Track last execution results
    private volatile Map<String, Object> lastExecutionResult;
    private volatile long lastTriggerTime;
    private volatile String lastTriggerReason;

    public EmergencyProtocol(ResilientBrokerClient client) {
        this.resilientClient = client;
        this.directClient = client.getDelegate(); // Bypass circuit breaker for emergencies
    }

    /**
     * Trigger the emergency protocol.
     * Uses compareAndSet for atomic check-and-trigger - no synchronized needed.
     * @param reason The cause of the emergency
     * @return Execution result with details of closed positions
     */
    public Map<String, Object> trigger(String reason) {
        // Atomic compare-and-set: only proceed if we're first to trigger
        if (!triggered.compareAndSet(false, true)) {
            logger.warn("Emergency protocol already triggered! Ignoring duplicate request: {}", reason);
            return Map.of(
                "status", "already_triggered",
                "message", "Emergency protocol was already triggered",
                "lastTriggerTime", lastTriggerTime,
                "lastReason", lastTriggerReason != null ? lastTriggerReason : "unknown"
            );
        }
        
        lastTriggerTime = System.currentTimeMillis();
        lastTriggerReason = reason;
        
        logger.error("🚨 EMERGENCY PROTOCOL ACTIVATED: {} 🚨", reason);
        
        Map<String, Object> result = new HashMap<>();
        result.put("status", "triggered");
        result.put("reason", reason);
        result.put("timestamp", lastTriggerTime);
        
        try {
            Map<String, Object> flattenResult = flattenAll();
            result.putAll(flattenResult);
            result.put("success", Boolean.TRUE.equals(flattenResult.get("flatConfirmed")));
        } catch (Exception e) {
            logger.error("CRITICAL ERROR executing emergency protocol", e);
            result.put("success", false);
            result.put("error", e.getMessage());
        }
        
        if (!Boolean.TRUE.equals(result.get("success"))) {
            // A partial/unknown panic outcome must reach the operator, not just
            // appear as an error in an ephemeral HTTP response or log buffer.
            com.trading.bot.TradingBot.sendCriticalAlert(
                "CRITICAL: trading panic incomplete",
                "Broker flat account and empty orders have not been confirmed. "
                    + "Inspect Alpaca positions and order statuses immediately. Reason: " + reason);
            com.trading.bot.TradingBot.logSystemEvent(
                "panic_incomplete", "Emergency broker reconciliation requires manual intervention");
        }
        lastExecutionResult = result;
        return result;
    }

    /** Keep broker protection working if any open order can race liquidation. */
    private Map<String, Object> flattenAll() throws Exception {
        Map<String, Object> result = new HashMap<>();
        List<Map<String, Object>> closed = new ArrayList<>();
        result.put("alpacaPositions", closed);
        result.put("alpacaOrdersCancelled", false);
        result.put("flatConfirmed", false);
        var before = directClient.getOpenOrders(null);
        if (before == null || !before.isArray() || !before.isEmpty()) {
            result.put("alpacaOrdersError", "Global orders working or unknown; protection retained; reconciliation required");
            return result;
        }

        try {
            // Fetch current positions after observing a clean global book.
            var currentPositions = directClient.getPositions();
            if (currentPositions == null) throw new IllegalStateException("Broker positions unavailable");
            for (Position pos : currentPositions) {
                try {
                    if (!resilientClient.hasDurableSellSafety() || !Double.isFinite(pos.quantity()) || pos.quantity() <= 0.0) {
                        throw new IllegalStateException("Short/flat position needs manual handling");
                    }
                    var open = directClient.getOpenOrders(pos.symbol());
                    if (open == null || !open.isArray() || !open.isEmpty()) {
                        throw new IllegalStateException("Pending orders remain for " + pos.symbol());
                    }
                    // Retains single-attempt idempotency while bypassing the
                    // circuit breaker for emergency liquidation.
                    resilientClient.placeOrderDirect(pos.symbol(), pos.quantity(),
                        "sell", "market", "day", null);
                    closed.add(Map.of(
                        "symbol", pos.symbol(), "quantity", pos.quantity(),
                        "platform", "alpaca", "status", "filled"));
                } catch (Exception e) {
                    logger.error("PANIC: SELL fill unconfirmed for {}", pos.symbol(), e);
                    closed.add(Map.of(
                        "symbol", pos.symbol(), "quantity", pos.quantity(),
                        "platform", "alpaca", "status", "failed",
                        "error", "Broker status unresolved; manual review required"));
                }
            }
        } catch (Exception e) {
            logger.error("PANIC: unable to obtain final broker positions", e);
            result.put("alpacaPositionsError", "Broker positions unavailable; manual intervention required");
        }
        var remaining = directClient.getPositions();
        var orders = directClient.getOpenOrders(null);
        boolean allConfirmed = !result.containsKey("alpacaPositionsError")
                && closed.stream().allMatch(position -> "filled".equals(position.get("status")))
                && remaining != null && remaining.isEmpty() && orders != null && orders.isArray() && orders.isEmpty();
        result.put("flatConfirmed", allConfirmed);
        return result;
    }

    /**
     * Reset the emergency protocol so it can be triggered again.
     * Use with caution - only after system has stabilized.
     */
    public Map<String, Object> reset() {
        boolean wasTriggered = triggered.getAndSet(false);
        logger.warn("🔄 Emergency Protocol RESET (was triggered: {})", wasTriggered);
        
        return Map.of(
            "status", "reset",
            "wasTriggered", wasTriggered,
            "previousTriggerTime", lastTriggerTime,
            "previousReason", lastTriggerReason != null ? lastTriggerReason : "none"
        );
    }
    
    public boolean isTriggered() {
        return triggered.get();
    }

    public Map<String, Object> getLastExecutionResult() {
        return lastExecutionResult;
    }

    public long getLastTriggerTime() {
        return lastTriggerTime;
    }

    /** Reason passed to the most recent {@link #trigger}, or null if never triggered this process. */
    public String getLastTriggerReason() {
        return lastTriggerReason;
    }
}
