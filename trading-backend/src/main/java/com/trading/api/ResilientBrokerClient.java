package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.model.Bar;
import com.trading.api.model.BracketOrderResult;
import com.trading.api.model.Position;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Production-grade wrapper for any BrokerClient with resilience patterns.
 *
 * Features:
 * - Circuit Breaker: Prevents cascading failures
 * - Rate Limiter: Respects broker's request-per-minute limit
 * - Retry: Automatic retry on transient failures
 * - Metrics: Tracks latency and success/failure rates
 *
 * This is a decorator pattern - wraps the base BrokerClient with resilience.
 */
public class ResilientBrokerClient {
    private static final Logger logger = LoggerFactory.getLogger(ResilientBrokerClient.class);

    /** Broker cancellation is final only for terminal statuses with zero filled shares. */
    public static boolean isConfirmedNoFillCancellation(JsonNode order) {
        if (order == null || !order.isObject()) return false;
        String status = order.path("status").asText("");
        if (!("canceled".equals(status) || "expired".equals(status) || "rejected".equals(status))) return false;
        try {
            return Double.parseDouble(order.path("filled_qty").asText("NaN")) == 0.0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private final BrokerClient delegate;
    private final CircuitBreaker circuitBreaker;
    private final RateLimiter rateLimiter;
    private final Retry retry;
    private final MeterRegistry meterRegistry;
    private final java.time.Clock mutationClock;

    // Enabled by production orchestration before ProfileManager is constructed.
    private com.trading.persistence.TradeDatabase durableOrderDatabase;
    private String durableOrderBroker;

    public boolean hasDurableSellSafety() {
        return durableOrderDatabase != null;
    }

    /**
     * Authoritative average execution price for the durable SELL intent.
     * Missing/invalid broker fill details are UNKNOWN, never a quote fallback.
     */
    public double getConfirmedSellFillPrice(String symbol) {
        var db = durableOrderDatabase;
        if (db == null) throw new IllegalStateException("Durable SELL accounting not configured");
        requireUnambiguousSellIdentity(db, durableOrderBroker, symbol);
        var intent = db.getBrokerExitIntent(durableOrderBroker, symbol);
        if (intent == null || !"CONSUMED".equals(intent.state())) {
            throw new IllegalStateException("No consumed SELL intent for " + symbol);
        }
        var order = getOrderByClientOrderId(intent.clientOrderId());
        if (!matchesTrackedSell(order, symbol, intent.clientOrderId(), intent.quantity(), false)
                || !"filled".equals(order.path("status").asText(""))) {
            throw new IllegalStateException("Broker SELL not fully filled for " + symbol);
        }
        try {
            double qty = Double.parseDouble(order.path("filled_qty").asText("NaN"));
            double price = Double.parseDouble(order.path("filled_avg_price").asText("NaN"));
            if (!Double.isFinite(qty) || qty <= 0.0
                || Math.abs(qty - intent.quantity()) > 0.0000001
                || !Double.isFinite(price) || price <= 0.0) {
                throw new IllegalStateException("Incomplete broker SELL fill for " + symbol);
            }
            requireUnambiguousSellIdentity(db, durableOrderBroker, symbol);
            if (!intent.equals(db.getBrokerExitIntent(durableOrderBroker, symbol))) {
                throw new IllegalStateException("SELL fill price ownership changed for " + symbol);
            }
            return price;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Malformed broker SELL fill for " + symbol, e);
        }
    }

    public void enableDurableSellSafety(com.trading.persistence.TradeDatabase database, String broker) {
        this.durableOrderDatabase = java.util.Objects.requireNonNull(database);
        this.durableOrderBroker = java.util.Objects.requireNonNull(broker);
    }

    private void submitSafelyTrackedSell(String symbol, double qty, String type,
                                         String tif, Double limitPrice, boolean bypassCircuitBreaker) {
        submitSafelyTrackedSell(symbol, qty, type, tif, limitPrice, bypassCircuitBreaker, null);
    }

    /** Positive local evidence that this invocation stopped BEFORE calling the broker delegate. */
    public static final class MutationDeadlineElapsed extends IllegalStateException {
        private final boolean etfEvidenceExpired;
        private MutationDeadlineElapsed() { this(false); }
        private MutationDeadlineElapsed(boolean etfEvidenceExpired) {
            super(etfEvidenceExpired ? "ETF evidence expired before broker mutation"
                    : "Regular session deadline elapsed before broker mutation");
            this.etfEvidenceExpired = etfEvidenceExpired;
        }
        public boolean isEtfEvidenceExpired() { return etfEvidenceExpired; }
    }

    private void dispatchTrackedSell(String symbol, double qty, String type, String tif, Double price,
            String orderId, java.time.Instant deadline, java.util.concurrent.atomic.AtomicBoolean delegateStarted) {
        if (deadline != null && delegate instanceof AlpacaClient alpaca) {
            try {
                alpaca.placeOrderTrackedBefore(symbol, qty, "sell", type, tif, price, orderId, deadline, mutationClock);
            } catch (AlpacaClient.TransportDeadlineElapsed beforeHttp) {
                // The concrete transport positively attested that HTTP send never started.
                delegateStarted.set(false);
                throw new MutationDeadlineElapsed();
            }
        } else {
            delegate.placeOrderTracked(symbol, qty, "sell", type, tif, price, orderId);
        }
    }

    private void requireMutationBefore(java.time.Instant deadline) {
        if (deadline != null && !mutationClock.instant().isBefore(deadline)) {
            throw new MutationDeadlineElapsed();
        }
    }

    /** EOD must use the same durable SELL gateway, with a final deadline check inside the mutation. */
    public void placeEodSellBefore(String symbol, double qty, java.time.Instant deadline) {
        java.util.Objects.requireNonNull(deadline);
        if (!hasDurableSellSafety()) throw new IllegalStateException("Durable SELL safety unavailable");
        submitSafelyTrackedSell(symbol, qty, "market", "day", null, false, deadline);
    }

    /** Preserve the urgent circuit-breaker bypass, but never bypass the regular-session deadline. */
    public void placeUrgentSellBefore(String symbol, double qty, java.time.Instant deadline) {
        java.util.Objects.requireNonNull(deadline);
        if (!hasDurableSellSafety()) throw new IllegalStateException("Durable SELL safety unavailable");
        submitSafelyTrackedSell(symbol, qty, "market", "day", null, true, deadline);
    }

    public record OwnedUrgentSellFill(String clientOrderId, double price, java.time.Instant filledAt) {}

    /** Exact full-lot EOD accounting; retain the normal circuit-breaker and deadline. */
    public OwnedUrgentSellFill placeOwnedEodSellBefore(String symbol, double qty, java.time.Instant deadline,
            com.trading.persistence.TradeDatabase.UrgentRetryOwner owner) {
        java.util.Objects.requireNonNull(deadline);
        java.util.Objects.requireNonNull(owner);
        if (!hasDurableSellSafety() || owner.quantity() != qty) {
            throw new IllegalStateException("EOD lot ownership unavailable or quantity changed");
        }
        return java.util.Objects.requireNonNull(
                submitSafelyTrackedSell(symbol, qty, "market", "day", null, false, deadline, owner));
    }

    /** Retry only the original immutable lot captured by the fresh in-process trigger. */
    public OwnedUrgentSellFill placeOwnedUrgentSellBefore(String symbol, double qty, java.time.Instant deadline,
            com.trading.persistence.TradeDatabase.UrgentRetryOwner owner) {
        java.util.Objects.requireNonNull(deadline);
        java.util.Objects.requireNonNull(owner);
        if (!hasDurableSellSafety() || owner.quantity() != qty) {
            throw new IllegalStateException("Urgent retry ownership unavailable or quantity changed");
        }
        return java.util.Objects.requireNonNull(
                submitSafelyTrackedSell(symbol, qty, "market", "day", null, true, deadline, owner));
    }

    /**
     * Admission scope for one synchronous operation, from BEFORE any durable
     * claim through its last local acknowledgement. Callers making a journal
     * write outside this gateway must acquire their own outer scope. Scope
     * admission is not release authorization; no freeze activation exists.
     */
    public interface MutationScope extends AutoCloseable {
        @Override void close();
    }

    public MutationScope beginMutationScope() {
        var permit = AlpacaClient.MUTATIONS.enterMutation();
        return permit::close;
    }

    /**
     * Non-critical synchronous background jobs must defer without stamping a
     * completed attempt while process mutation admission is closed.
     * The caller owns the remaining local work until the permit closes.
     * This only admits work; it cannot activate a freeze.
     */
    public static final String BACKGROUND_MUTATION_DEFERRED = "MUTATION_ADMISSION_CLOSED";

    public static Optional<MutationScope> tryBeginBackgroundMutationScope() {
        try {
            var permit = AlpacaClient.MUTATIONS.enterMutation();
            return Optional.<MutationScope>of(permit::close);
        } catch (BrokerMutationBarrier.MutationFrozen frozen) {
            return Optional.empty();
        }
    }

    private void submitSafelyTrackedSell(String symbol, double qty, String type,
                                         String tif, Double limitPrice, boolean bypassCircuitBreaker,
                                         java.time.Instant deadline) {
        submitSafelyTrackedSell(symbol, qty, type, tif, limitPrice, bypassCircuitBreaker, deadline, null);
    }

    private OwnedUrgentSellFill submitSafelyTrackedSell(String symbol, double qty, String type,
                                         String tif, Double limitPrice, boolean bypassCircuitBreaker,
                                         java.time.Instant deadline,
                                         com.trading.persistence.TradeDatabase.UrgentRetryOwner owner) {
        requireMutationBefore(deadline);
        // Freeze must see the durable claim, broker call and journal
        // acknowledgement as one admitted operation. The transport's inner
        // scope can be admitted on this thread while a drain is waiting.
        try (var scope = beginMutationScope()) {
            return submitSafelyTrackedSellAdmitted(symbol, qty, type, tif, limitPrice, bypassCircuitBreaker, deadline, owner);
        }
    }

    private OwnedUrgentSellFill submitSafelyTrackedSellAdmitted(String symbol, double qty, String type,
                                                 String tif, Double limitPrice, boolean bypassCircuitBreaker,
                                                 java.time.Instant deadline,
                                                 com.trading.persistence.TradeDatabase.UrgentRetryOwner owner) {
        requireMutationBefore(deadline);
        var db = durableOrderDatabase;
        if (db == null) {
            // Compatibility with historical non-production mock clients; live
            // orchestration must call enableDurableSellSafety before trading.
            if (bypassCircuitBreaker) {
                delegate.placeOrder(symbol, qty, "sell", type, tif, limitPrice);
            } else {
                executeMutation("placeOrder", () -> {
                    delegate.placeOrder(symbol, qty, "sell", type, tif, limitPrice);
                    return null;
                });
            }
            return null;
        }
        String broker = durableOrderBroker;
        // Discretionary exits release protective orders first. A resting LIMIT
        // could leave exposure without a stop; production tracked exits are MARKET.
        final String executionType = "market";
        final String executionTif = "day";
        final Double executionLimit = null;
        requireUnambiguousSellIdentity(db, broker, symbol);
        var intent = db.getBrokerExitIntent(broker, symbol);
        if (intent == null) {
            // A stale local position is never permission to sell shares that the
            // broker says we no longer own (e.g. native stop filled meanwhile).
            // Check immediately before minting a new durable SELL identifier.
            final List<Position> brokerPositions;
            try {
                brokerPositions = delegate.getPositions();
            } catch (Exception e) {
                throw new IllegalStateException("Cannot verify broker quantity before SELL", e);
            }
            if (brokerPositions == null) {
                throw new IllegalStateException("Broker positions unavailable before SELL");
            }
            var matchingPositions = brokerPositions.stream()
                .filter(p -> symbol.equalsIgnoreCase(p.symbol()))
                .toList();
            if (matchingPositions.size() != 1 || !symbol.equals(matchingPositions.getFirst().symbol())
                    || !matchingPositions.getFirst().isConfirmedLong()) {
                throw new IllegalStateException("SELL blocked: broker long position unconfirmed for " + symbol);
            }
            double brokerQty = matchingPositions.getFirst().quantity();
            if (!Double.isFinite(qty) || qty <= 0 || !Double.isFinite(brokerQty)
                    || (owner == null ? Math.abs(brokerQty - qty) > 0.0000001 : brokerQty != qty)) {
                // P0 containment: auto partial exits need a dedicated durable
                // quantity-aware lifecycle. Until then, do not split a position
                // across multiple overlapping SELL intents.
                throw new IllegalStateException("SELL blocked: only full-position exits are enabled; requested "
                    + qty + ", broker holds " + brokerQty + " of " + symbol);
            }
            requireMutationBefore(deadline);
            String id = "atp_sell_" + java.util.UUID.randomUUID().toString().replace("-", "");
            if (owner == null ? db.claimBrokerExitIntent(broker, symbol, id, qty)
                    : db.claimBrokerExitIntent(broker, symbol, id, qty, owner)) {
                intent = db.getBrokerExitIntent(broker, symbol);
                if (intent == null) throw new IllegalStateException("Persisted SELL intent disappeared");
                if (!id.equals(intent.clientOrderId())
                        || (owner != null && !db.matchesUrgentExitIntent(broker, symbol, id, owner))) {
                    throw new IllegalStateException("SELL intent ownership changed after claim");
                }
                requireUnambiguousSellIdentity(db, broker, symbol);
                final String orderId = id;
                // Track the delegate boundary, not the response. A transport failure
                // after entering the delegate remains ambiguous.
                var delegateStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
                try {
                    if (bypassCircuitBreaker) {
                        requireMutationBefore(deadline);
                        delegateStarted.set(true);
                        dispatchTrackedSell(symbol, qty, executionType, executionTif, executionLimit, orderId, deadline, delegateStarted);
                    } else {
                        executeMutation("placeOrderTracked", () -> {
                            requireMutationBefore(deadline);
                            delegateStarted.set(true);
                            dispatchTrackedSell(symbol, qty, executionType, executionTif, executionLimit, orderId, deadline, delegateStarted);
                            return null;
                        });
                    }
                } catch (MutationDeadlineElapsed beforeSend) {
                    if (!delegateStarted.get()) {
                        try {
                            if (!db.releaseLocallyUnsubmittedBrokerExitIntent(broker, symbol, orderId)) {
                                beforeSend.addSuppressed(new IllegalStateException("Unsubmitted SELL ownership changed"));
                            }
                        } catch (RuntimeException cleanupFailure) {
                            beforeSend.addSuppressed(cleanupFailure);
                        }
                    }
                    throw beforeSend;
                }
            } else {
                intent = db.getBrokerExitIntent(broker, symbol);
                if (intent == null) {
                    throw new IllegalStateException("SELL blocked: unresolved lot or protected exit requires reconciliation");
                }
            }
        }
        if (intent == null) throw new IllegalStateException("SELL order intent state is unknown");
        if (owner != null && !db.matchesUrgentExitIntent(broker, symbol, intent.clientOrderId(), owner)) {
            throw new IllegalStateException("Existing SELL intent is not owned by the original urgent retry lot");
        }
        if ("CONSUMED".equals(intent.state())) {
            throw new IllegalStateException("Previous SELL was already confirmed and processed; await portfolio reconciliation");
        }
        // Never issue a second POST while the previous order is unresolved.
        var order = getOrderByClientOrderId(intent.clientOrderId());
        if (!matchesTrackedSell(order, symbol, intent.clientOrderId(), intent.quantity(), owner != null)
                || (owner != null && !db.matchesUrgentExitIntent(broker, symbol, intent.clientOrderId(), owner))) {
            throw new IllegalStateException("SELL evidence or lot ownership changed; keep intent locked");
        }
        requireUnambiguousSellIdentity(db, broker, symbol);
        String status = order.path("status").asText("");
        double filled;
        try {
            filled = Double.parseDouble(order.path("filled_qty").asText("NaN"));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("SELL fill quantity unavailable, keep intent locked", e);
        }
        if ("filled".equals(status) && Double.isFinite(filled) && filled > 0.0
                && (owner == null ? Math.abs(filled - intent.quantity()) <= 0.0000001
                                  : exactOwnedQuantity(order.path("filled_qty"), owner.quantity()))) {
            // A different (e.g. residual) caller quantity is not proof that this
            // full historical execution belongs to that caller's accounting.
            if (!Double.isFinite(qty) || qty <= 0 || Math.abs(qty - intent.quantity()) > 0.0000001) {
                throw new IllegalStateException("SELL caller quantity changed; await reconciliation");
            }
            double price;
            try {
                price=Double.parseDouble(order.path("filled_avg_price").asText("NaN"));
            } catch (NumberFormatException missing) {
                throw new IllegalStateException("SELL average fill price unavailable; retain intent",missing);
            }
            if (!Double.isFinite(price) || price<=0.0) {
                throw new IllegalStateException("SELL average fill price unavailable; retain intent");
            }
            // A broker fill may satisfy exactly ONE caller. Do not release the
            // lock until a later broker-flat reconciliation; otherwise another
            // exit path can accidentally reuse this historical execution.
            java.time.Instant filledAt = null;
            if (owner != null) {
                try {
                    if (!order.path("filled_at").isTextual()) throw new java.time.DateTimeException("Missing fill timestamp");
                    filledAt = java.time.Instant.parse(order.path("filled_at").textValue());
                } catch (java.time.DateTimeException invalid) {
                    throw new IllegalStateException("Urgent retry SELL fill time unavailable", invalid);
                }
                if (filledAt.isBefore(owner.entryTime()) || filledAt.isAfter(mutationClock.instant())) {
                    throw new IllegalStateException("Urgent retry SELL fill time does not belong to the original lot");
                }
            }
            if (!(owner == null ? db.consumeBrokerExitFill(broker, symbol, intent.clientOrderId())
                    : db.consumeBrokerExitFill(broker, symbol, intent.clientOrderId(), owner))) {
                throw new IllegalStateException("SELL execution has already been consumed or owner changed");
            }
            return owner == null ? null : new OwnedUrgentSellFill(intent.clientOrderId(), price, filledAt);
        }
        if (("partially_filled".equals(status) || "canceled".equals(status) || "expired".equals(status))
                && Double.isFinite(filled) && filled > 0 && filled < intent.quantity()) {
            double averagePrice = order.path("filled_avg_price").asDouble(Double.NaN);
            db.checkpointPartialSell(broker, symbol, intent.clientOrderId(), filled, averagePrice);
        }
        if (("canceled".equals(status) || "rejected".equals(status) || "expired".equals(status))
                && filled == 0) {
            db.releaseUnfilledBrokerExitIntent(broker, symbol, intent.clientOrderId());
            throw new IllegalStateException("SELL order terminated without a fill; reassess broker position");
        }
        throw new IllegalStateException("SELL order " + intent.clientOrderId()
            + " status=" + status + " filled=" + filled + "; awaiting broker terminal fill");
    }


    /** Negative identity gate only; never grants permission to send or book a SELL. */
    private static void requireUnambiguousSellIdentity(com.trading.persistence.TradeDatabase db, String broker, String symbol) {
        if (db.hasAmbiguousBrokerExitIntentIdentity(broker, symbol)) {
            throw new IllegalStateException("Ambiguous SELL journal or lot identity; keep intent locked");
        }
    }

    /** Exact broker order identity before any fill, partial checkpoint or terminal release. */
    private static boolean matchesTrackedSell(JsonNode order, String symbol, String clientOrderId,
            double quantity, boolean exactQuantity) {
        if (order == null || !order.path("id").isTextual() || order.path("id").textValue().isBlank()
                || !clientOrderId.equals(order.path("client_order_id").textValue())
                || !symbol.equals(order.path("symbol").textValue())
                || !"sell".equals(order.path("side").textValue())
                || !Double.isFinite(quantity) || quantity <= 0) return false;
        if (exactQuantity) return exactOwnedQuantity(order.path("qty"), quantity);
        try {
            double observed = Double.parseDouble(order.path("qty").asText("NaN"));
            return Double.isFinite(observed) && observed > 0 && Math.abs(observed - quantity) <= 0.0000001;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean exactOwnedQuantity(com.fasterxml.jackson.databind.JsonNode value, double quantity) {
        if (value == null || (!value.isNumber() && !value.isTextual())) return false;
        try {
            return new java.math.BigDecimal(value.asText()).compareTo(java.math.BigDecimal.valueOf(quantity)) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    public ResilientBrokerClient(BrokerClient delegate, MeterRegistry meterRegistry) {
        this(delegate, meterRegistry, java.time.Clock.systemUTC());
    }

    /** Deterministic deadline tests; production construction uses the UTC system clock. */
    protected ResilientBrokerClient(BrokerClient delegate, MeterRegistry meterRegistry,
                                    java.time.Clock mutationClock) {
        this(delegate, meterRegistry, mutationClock, null);
    }

    // Package-private permit injection for deterministic boundary tests.
    ResilientBrokerClient(BrokerClient delegate, MeterRegistry meterRegistry,
                          java.time.Clock mutationClock, RateLimiter testLimiter) {
        this.delegate = delegate;
        this.meterRegistry = meterRegistry;
        this.mutationClock = java.util.Objects.requireNonNull(mutationClock);

        // Circuit Breaker: Open after 50% failures in 10 requests
        // AUTO-RECOVERY: Wait only 15 seconds before trying again (faster for trading)
        // PDTRejectedException is a business-logic rejection, NOT an infrastructure failure
        var cbConfig = CircuitBreakerConfig.custom()
            .failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(15))  // Faster recovery for trading
            .slidingWindowSize(10)
            .permittedNumberOfCallsInHalfOpenState(5)  // More test calls in half-open
            .automaticTransitionFromOpenToHalfOpenEnabled(true)  // Auto-transition!
            .ignoreExceptions(PDTRejectedException.class, MutationDeadlineElapsed.class) // Local cutoff is not an API failure
            .build();
        this.circuitBreaker = CircuitBreaker.of("alpaca-api", cbConfig);

        // Rate Limiter: Alpaca allows 200 requests/minute
        // Use 150 to leave headroom for both profiles sharing this limiter
        var rlConfig = RateLimiterConfig.custom()
            .limitForPeriod(150)  // Conservative: 2 profiles share this
            .limitRefreshPeriod(Duration.ofMinutes(1))
            .timeoutDuration(Duration.ofSeconds(5))
            .build();
        this.rateLimiter = testLimiter == null ? RateLimiter.of("alpaca-api", rlConfig) : testLimiter;

        // Retry: 3 attempts with exponential backoff
        // Don't retry PDT rejections (business logic, retrying won't help)
        var retryConfig = RetryConfig.custom()
            .maxAttempts(3)
            .waitDuration(Duration.ofMillis(500))
            .retryExceptions(Exception.class)
            .ignoreExceptions(PDTRejectedException.class)
            .build();
        this.retry = Retry.of("alpaca-api", retryConfig);

        // Register circuit breaker metrics
        circuitBreaker.getEventPublisher()
            .onStateTransition(event ->
                logger.warn("Circuit breaker state changed: {}", event.getStateTransition()));

        // Start background health checker for auto-recovery
        startHealthBasedRecovery();

        logger.info("ResilientBrokerClient initialized with circuit breaker, rate limiter, and retry");
    }

    /**
     * Background thread that checks if API is healthy and resets circuit breaker.
     * This prevents the circuit breaker from being "stuck" in OPEN state.
     */
    private void startHealthBasedRecovery() {
        Thread.ofVirtual().name("circuit-breaker-recovery").start(() -> {
            while (true) {
                try {
                    Thread.sleep(45_000);  // Check every 45 seconds

                    if (circuitBreaker.getState() == CircuitBreaker.State.OPEN) {
                        logger.info("🔄 Circuit breaker is OPEN - testing API health...");

                        // Try a simple API call directly (bypass circuit breaker)
                        try {
                            var account = delegate.getAccount();
                            if (account != null && account.has("status")) {
                                logger.info("✅ API is healthy! Resetting circuit breaker.");
                                circuitBreaker.reset();
                            }
                        } catch (Exception e) {
                            logger.debug("API still unhealthy: {}", e.getMessage());
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    logger.debug("Health check error: {}", e.getMessage());
                }
            }
        });
    }

    /**
     * Manually reset the circuit breaker.
     * Call this when you know the API is healthy but circuit is stuck.
     */
    public void resetCircuitBreaker() {
        logger.info("🔄 Manual circuit breaker reset requested");
        circuitBreaker.reset();
    }

    /**
     * Get current circuit breaker state for health checks.
     */
    public String getCircuitBreakerState() {
        return circuitBreaker.getState().name();
    }

    /**
     * Get the underlying BrokerClient for components that need direct access.
     * Use sparingly - prefer the resilient wrapper methods when possible.
     * This is for read-only/sync operations that don't need full resilience.
     */
    public BrokerClient getDelegate() {
        return delegate;
    }

    /**
     * Execute a call with full resilience: rate limit -> retry -> circuit breaker -> metrics
     */
    private <T> T executeResilient(String operation, Supplier<T> supplier) {
        var timer = Timer.builder("alpaca.api.call")
            .tag("operation", operation)
            .register(meterRegistry);

        return timer.record(() -> {
            try {
                // Chain: RateLimiter -> Retry -> CircuitBreaker
                var decoratedSupplier = RateLimiter.decorateSupplier(rateLimiter,
                    Retry.decorateSupplier(retry,
                        CircuitBreaker.decorateSupplier(circuitBreaker, supplier)));

                T result = decoratedSupplier.get();

                // Record success
                meterRegistry.counter("alpaca.api.success",
                    "operation", operation).increment();

                return result;

            } catch (Exception e) {
                // Let PDTRejectedException propagate directly (not an infra failure)
                if (e instanceof PDTRejectedException) {
                    throw e;
                }
                Throwable cause = e.getCause();
                while (cause != null) {
                    if (cause instanceof PDTRejectedException) {
                        throw (PDTRejectedException) cause;
                    }
                    cause = cause.getCause();
                }

                // Record failure
                meterRegistry.counter("alpaca.api.failure",
                    "operation", operation,
                    "error", e.getClass().getSimpleName()).increment();

                logger.error("API call failed after retries: {}", operation, e);
                throw new RuntimeException("Alpaca API call failed: " + operation, e);
            }
        });
    }

    /**
     * Order mutations are not safe to retry automatically: an HTTP timeout does not mean
     * the broker rejected the order. A second POST can create an additional live order.
     * Keep rate limiting/circuit breaker, but require explicit broker reconciliation
     * before the caller decides whether a new order is needed.
     */
    private <T> T executeMutation(String operation, Supplier<T> supplier) {
        var timer = Timer.builder("alpaca.api.call")
            .tag("operation", operation)
            .register(meterRegistry);
        return timer.record(() -> {
            try {
                var decorated = RateLimiter.decorateSupplier(rateLimiter,
                    CircuitBreaker.decorateSupplier(circuitBreaker, supplier));
                T result = decorated.get();
                meterRegistry.counter("alpaca.api.success", "operation", operation).increment();
                return result;
            } catch (Exception e) {
                meterRegistry.counter("alpaca.api.failure", "operation", operation,
                    "error", e.getClass().getSimpleName()).increment();
                logger.error("Broker mutation {} failed (NOT retried; reconcile before retry)", operation, e);
                throw e;
            }
        });
    }

    // Delegate methods with resilience

    public JsonNode getAccount() {
        return executeResilient("getAccount", () -> {
            try {
                return delegate.getAccount();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    public List<Bar> getMarketHistory(String symbol, int limit) {
        return executeResilient("getMarketHistory", () -> {
            try {
                return delegate.getMarketHistory(symbol, limit);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    public List<Position> getPositions() {
        return executeResilient("getPositions", () -> {
            try {
                return delegate.getPositions();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    public void placeOrder(String symbol, double qty, String side, String type,
                          String timeInForce, Double limitPrice) {
        if ("sell".equalsIgnoreCase(side)) {
            submitSafelyTrackedSell(symbol, qty, type, timeInForce, limitPrice, false);
            return;
        }
        executeMutation("placeOrder", () -> {
            try {
                delegate.placeOrder(symbol, qty, side, type, timeInForce, limitPrice);
                return null;
            } catch (PDTRejectedException e) {
                throw e; // Propagate directly — not an infra failure
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /**
     * Place a bracket order with resilience patterns.
     *
     * @return BracketOrderResult indicating whether server-side protection was applied.
     *         For fractional quantities, returns result with hasBracketProtection=false,
     *         meaning client-side SL/TP monitoring is required.
     */
    public BracketOrderResult placeBracketOrder(String symbol, double qty, String side,
                                 double takeProfitPrice, double stopLossPrice,
                                 Double stopLossLimitPrice, Double limitPrice) {
        return executeMutation("placeBracketOrder", () ->
            delegate.placeBracketOrder(symbol, qty, side, takeProfitPrice,
                stopLossPrice, stopLossLimitPrice, limitPrice)
        );
    }

    /** P0: single-attempt durable-id submission, never automatic retries. */
    public BracketOrderResult placeBracketOrderTracked(String symbol, double qty, String side,
            double takeProfitPrice, double stopLossPrice, Double stopLossLimitPrice,
            Double limitPrice, String clientOrderId) {
        return executeMutation("placeBracketOrderTracked",
            () -> delegate.placeBracketOrderTracked(symbol, qty, side,
                takeProfitPrice, stopLossPrice, stopLossLimitPrice, limitPrice, clientOrderId));
    }

    /** Revalidate the caller's ETF evidence after admission waits, immediately before the delegate.
     * The local deadline exception is positive evidence that no delegate invocation occurred.
     */
    public BracketOrderResult placeBracketOrderTracked(String symbol, double qty, String side,
            double takeProfitPrice, double stopLossPrice, Double stopLossLimitPrice,
            Double limitPrice, String clientOrderId, java.util.function.BooleanSupplier evidenceStillValid) {
        java.util.Objects.requireNonNull(evidenceStillValid);
        return executeMutation("placeBracketOrderTracked", () -> {
            if (!evidenceStillValid.getAsBoolean()) throw new MutationDeadlineElapsed(true);
            return delegate.placeBracketOrderTracked(symbol, qty, side, takeProfitPrice, stopLossPrice,
                    stopLossLimitPrice, limitPrice, clientOrderId);
        });
    }

    public JsonNode getOrderById(String orderId) {
        return executeResilient("getOrderById", () -> delegate.getOrderById(orderId));
    }

    public JsonNode getOrderByClientOrderId(String clientOrderId) {
        return executeResilient("getOrderByClientOrderId",
            () -> delegate.getOrderByClientOrderId(clientOrderId));
    }

    public void cancelAllOrders() {
        executeMutation("cancelAllOrders", () -> {
            try {
                delegate.cancelAllOrders();
                return null;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    public Optional<Bar> getLatestBar(String symbol) {
        return executeResilient("getLatestBar", () -> {
            try {
                return delegate.getLatestBar(symbol);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    public java.util.Map<String,List<Bar>> scanBars(java.util.Collection<String> symbols, String frame,
            java.time.Instant start, java.time.Instant through) {
        if (!(delegate instanceof AlpacaClient alpaca) || symbols.isEmpty()) return java.util.Map.of();
        return executeResilient("scanBars", () -> {
            try {
                return alpaca.scanBars(symbols,frame,start,through);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Cancelled batch",cancelled);
            } catch (Exception unavailable) {
                throw new IllegalStateException("Batch unavailable",unavailable);
            }
        });
    }

    public List<Bar> getBars(String symbol, String timeframe, int limit) {
        return executeResilient("getBars", () -> {
            try {
                return delegate.getBars(symbol, timeframe, limit);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Broker read needed for entry reconciliation. Fails closed if the delegate fails. */
    public JsonNode getOrderHistory(String symbol, int limit) {
        return executeResilient("getOrderHistory", () -> delegate.getOrderHistory(symbol, limit));
    }

    public JsonNode getOpenOrders(String symbol) {
        return executeResilient("getOpenOrders", () -> {
            return delegate.getOpenOrders(symbol);
        });
    }

    public void cancelOrder(String orderId) {
        executeMutation("cancelOrder", () -> {
            delegate.cancelOrder(orderId);
            return null;
        });
    }

    /**
     * Place a sell order bypassing the circuit breaker.
     * Used for critical protective exits (stop-loss, emergency) that must execute
     * even when the circuit breaker is open due to other failures.
     * Still respects rate limiting.
     */
    public void placeOrderDirect(String symbol, double qty, String side, String type,
                                 String timeInForce, Double limitPrice) {
        logger.info("DIRECT ORDER (bypass circuit breaker): {} {} {} qty={}", side, type, symbol, qty);
        if ("sell".equalsIgnoreCase(side)) {
            submitSafelyTrackedSell(symbol, qty, type, timeInForce, limitPrice, true);
        } else {
            delegate.placeOrder(symbol, qty, side, type, timeInForce, limitPrice);
        }
    }

    /**
     * Place a native GTC stop-market sell order for fractional positions.
     * Goes through the circuit breaker like normal orders.
     */
    public void placeNativeStopOrder(String symbol, double qty, double stopPrice) {
        executeMutation("placeNativeStopOrder", () -> {
            try {
                delegate.placeNativeStopOrder(symbol, qty, stopPrice);
                return null;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Request a broker-native modification without canceling the working stop. */
    public JsonNode latestExitQuote(String symbol) {
        return executeResilient("latestExitQuote", () -> delegate.latestExitQuote(symbol));
    }

    public JsonNode amendExitLimit(String orderId, String clientId, java.math.BigDecimal price) {
        return amendExitLimitBefore(orderId, clientId, price, null);
    }

    public JsonNode amendExitLimitBefore(String orderId, String clientId, java.math.BigDecimal price,
                                         java.time.Instant deadline) {
        requireMutationBefore(deadline);
        return executeMutation("amendExitLimit", () -> {
            requireMutationBefore(deadline);
            try {
                if (deadline != null && delegate instanceof AlpacaClient alpaca) {
                    try {
                        return alpaca.amendExitLimitBefore(orderId, clientId, price, deadline, mutationClock);
                    } catch (AlpacaClient.TransportDeadlineElapsed beforeHttp) {
                        // Convert only our concrete, pre-dispatch signal, outside the
                        // ambiguous delegate exception handler below.
                        throw beforeHttp;
                    }
                }
                return delegate.amendExitLimit(orderId, clientId, price);
            } catch (AlpacaClient.TransportDeadlineElapsed beforeHttp) {
                if (delegate instanceof AlpacaClient) throw new MutationDeadlineElapsed();
                throw new IllegalStateException("Amendment submission outcome unknown", beforeHttp);
            } catch (MutationDeadlineElapsed downstream) {
                // Only this gateway's local pre-delegate check is safe to classify as never sent.
                throw new IllegalStateException("Amendment submission outcome unknown", downstream);
            }
        });
    }

    public void replaceOrder(String orderId, Double qty, Double limitPrice, Double stopPrice) {
        if (orderId == null || orderId.isBlank() || stopPrice == null || !Double.isFinite(stopPrice) || stopPrice<=0) {
            throw new IllegalArgumentException("Invalid native stop replacement");
        }
        executeMutation("replaceOrder", () -> {
            delegate.replaceOrder(orderId,qty,limitPrice,stopPrice);
            return null;
        });
    }

    /**
     * Get metrics for monitoring
     */
    public CircuitBreakerMetrics getMetrics() {
        var metrics = circuitBreaker.getMetrics();
        return new CircuitBreakerMetrics(
            metrics.getNumberOfSuccessfulCalls(),
            metrics.getNumberOfFailedCalls(),
            metrics.getFailureRate(),
            circuitBreaker.getState().name()
        );
    }

    public record CircuitBreakerMetrics(
        long successfulCalls,
        long failedCalls,
        float failureRate,
        String state
    ) {}
}

