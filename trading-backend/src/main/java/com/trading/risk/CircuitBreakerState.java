package com.trading.risk;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-broker session circuit breaker.
 *
 * Two trip conditions:
 *   1. Consecutive losing trades ≥ {@code maxConsecutiveLosses}
 *   2. Session $-drawdown / sessionStartEquity ≥ {@code maxDrawdownPct}
 *
 * When tripped, {@link #shouldHaltEntries()} returns true until {@link #resetForNewSession(double)}
 * is called (typically at NY session open). All counters auto-reset on a new NY trading date.
 * Until a finite positive equity observation arrives, new entries are halted. The first valid
 * observation after startup arms the baseline even when the NY date has not changed.
 * State remains in memory: this does not reconstruct losses or a trip from before a restart.
 *
 * Thread-safe: a single {@link ReentrantLock} guards all mutable state. Reads acquire the lock
 * to publish a consistent snapshot.
 */
public final class CircuitBreakerState {

    private static final ZoneId NY = ZoneId.of("America/New_York");

    private final int maxConsecutiveLosses;
    private final double maxDrawdownPct;
    private final Clock clock;

    private final ReentrantLock lock = new ReentrantLock();

    private int consecutiveLosses = 0;
    private double sessionStartEquity = 0.0;
    private double sessionLowEquity = 0.0;
    private LocalDate sessionDate;
    private boolean equityUnavailable = true;
    private TripReason tripped = null;

    public enum TripReason { CONSECUTIVE_LOSSES, SESSION_DRAWDOWN, EQUITY_UNAVAILABLE, TRADE_OUTCOME_UNAVAILABLE }

    public CircuitBreakerState(int maxConsecutiveLosses, double maxDrawdownPct) {
        this(maxConsecutiveLosses, maxDrawdownPct, Clock.system(NY));
    }

    CircuitBreakerState(int maxConsecutiveLosses, double maxDrawdownPct, Clock clock) {
        if (!Double.isFinite(maxDrawdownPct)) {
            throw new IllegalArgumentException("Drawdown threshold must be finite");
        }
        this.maxConsecutiveLosses = Math.max(1, maxConsecutiveLosses);
        this.maxDrawdownPct = Math.max(0.0, maxDrawdownPct);
        this.clock = java.util.Objects.requireNonNull(clock, "clock").withZone(NY);
        this.sessionDate = LocalDate.now(this.clock);
    }

    public void resetForNewSession(double currentEquity) {
        lock.lock();
        try {
            // An invalid broker response must not clear an existing trip or replace its baseline.
            if (!validEquity(currentEquity)) {
                equityUnavailable = true;
                return;
            }
            consecutiveLosses = 0;
            sessionStartEquity = currentEquity;
            sessionLowEquity = currentEquity;
            sessionDate = LocalDate.now(clock);
            tripped = null;
            equityUnavailable = false;
        } finally {
            lock.unlock();
        }
    }

    /** Reset on a new NY date; initialize the first valid same-day observation after startup. */
    public void rolloverIfNewDay(double currentEquity) {
        lock.lock();
        try {
            LocalDate today = LocalDate.now(clock);
            if (!today.equals(sessionDate)) {
                consecutiveLosses = 0;
                sessionStartEquity = 0.0;
                sessionLowEquity = 0.0;
                sessionDate = today;
                tripped = null;
                equityUnavailable = true;
            }
            observeEquity(currentEquity);
        } finally {
            lock.unlock();
        }
    }

    /** Record an outcome ($-pnl signed). Loss = pnl < 0; pnl == 0 leaves the streak unchanged. */
    public void recordTrade(double pnl) {
        lock.lock();
        try {
            if (!Double.isFinite(pnl)) {
                // The realized outcome is unknown. Preserve the streak and any earlier trip.
                if (tripped == null) tripped = TripReason.TRADE_OUTCOME_UNAVAILABLE;
                return;
            }
            if (pnl < 0) {
                consecutiveLosses++;
                if (consecutiveLosses >= maxConsecutiveLosses && tripped == null) {
                    tripped = TripReason.CONSECUTIVE_LOSSES;
                }
            } else if (pnl > 0) {
                consecutiveLosses = 0;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Update session low watermark; unavailable equity blocks entries without erasing prior state. */
    public void updateEquity(double currentEquity) {
        lock.lock();
        try {
            observeEquity(currentEquity);
        } finally {
            lock.unlock();
        }
    }

    // Caller holds lock. Only a new NY date or explicit valid reset can clear a real trip.
    private void observeEquity(double currentEquity) {
        if (!validEquity(currentEquity)) {
            equityUnavailable = true;
            return;
        }
        equityUnavailable = false;
        if (sessionStartEquity <= 0.0) {
            // The constructor date already equals today. Do not wait until tomorrow to arm drawdown.
            sessionStartEquity = currentEquity;
            sessionLowEquity = currentEquity;
        } else if (currentEquity < sessionLowEquity) {
            sessionLowEquity = currentEquity;
        }
        if (tripped == null) {
            double drawdown = (sessionStartEquity - sessionLowEquity) / sessionStartEquity;
            if (drawdown >= maxDrawdownPct) {
                tripped = TripReason.SESSION_DRAWDOWN;
            }
        }
    }

    private static boolean validEquity(double value) {
        return Double.isFinite(value) && value > 0.0;
    }

    /** Read the account-specific latch before allowing entries and persist any trip seen in this cycle. */
    public void syncSessionTrip(com.trading.persistence.TradeDatabase database, String broker, String accountId) {
        lock.lock();
        try {
            var stored = database.syncSessionTrip(broker, accountId, sessionDate, tripped);
            if (stored.isPresent()) tripped = stored.get();
        } finally {
            lock.unlock();
        }
    }

    public boolean shouldHaltEntries() {
        lock.lock();
        try {
            return tripped != null || equityUnavailable;
        } finally {
            lock.unlock();
        }
    }

    public TripReason tripReason() {
        lock.lock();
        try {
            return tripped != null ? tripped : (equityUnavailable ? TripReason.EQUITY_UNAVAILABLE : null);
        } finally {
            lock.unlock();
        }
    }

    public int getConsecutiveLosses() {
        lock.lock();
        try {
            return consecutiveLosses;
        } finally {
            lock.unlock();
        }
    }

    public double getSessionDrawdownPct() {
        lock.lock();
        try {
            if (sessionStartEquity <= 0) return 0.0;
            return (sessionStartEquity - sessionLowEquity) / sessionStartEquity;
        } finally {
            lock.unlock();
        }
    }

    public ZonedDateTime sessionStartedAt() {
        lock.lock();
        try {
            return sessionDate.atStartOfDay(NY);
        } finally {
            lock.unlock();
        }
    }
}
