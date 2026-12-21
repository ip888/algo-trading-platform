package com.trading.risk;

import com.trading.persistence.SessionRiskCheckpoint;
import com.trading.persistence.TradeDatabase;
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
 * Live Alpaca observations persist a session checkpoint. Recovered checkpoints need broker
 * reconciliation before the process can authorize new entries in that session.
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
    private final String checkpointWriter = java.util.UUID.randomUUID().toString();
    private TradeDatabase sessionDatabase;
    private String checkpointAccount;
    private LocalDate checkpointDate;
    private LocalDate recoveryBlockedDate;
    private LocalDate unboundTradeDate;
    private LocalDate missingBaselineDate;
    // False once this instance has adopted a checkpoint row it did not itself create (a
    // recovered/restarted process reading yesterday's — or another writer's — row for today).
    // The DB row is single-writer by design (see saveRiskCheckpoint's writer guard), so such an
    // instance can verify state and resume trading but must not attempt to persist a checkpoint
    // under its own writer id — that write would always be rejected.
    private TradeDatabase.OwnedCheckpoint pendingClaim;
    private boolean checkpointOwned = true;


    public enum TripReason { CONSECUTIVE_LOSSES, SESSION_DRAWDOWN, EQUITY_UNAVAILABLE, TRADE_OUTCOME_UNAVAILABLE, SESSION_HISTORY_UNVERIFIED }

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
            if (sessionDatabase == null) {
                unboundTradeDate = LocalDate.now(clock);
            } else {
                LocalDate today = LocalDate.now(clock);
                if (!today.equals(checkpointDate)) {
                    recoveryBlockedDate = today;
                } else {
                    try {
                        if (today.equals(recoveryBlockedDate)) {
                            // Other profile managers sharing the account must also fail closed
                            // if a recovered process observes a trade outside their checkpoint.
                            sessionDatabase.syncSessionTrip("alpaca", checkpointAccount, today,
                                    tripped == null ? TripReason.SESSION_HISTORY_UNVERIFIED : tripped);
                        } else {
                            persistObservedRisk();
                        }
                    } catch (RuntimeException failure) {
                        recoveryBlockedDate = today;
                    }
                }
            }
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

    /** Bind the live Alpaca account before evaluating exits. A checkpoint alone cannot prove which
     * fills or cash movements occurred while this process was down. Never resume that session
     * from the checkpoint until a complete broker reconciliation exists.
     *
     * @param brokerReconciled whether this cycle's broker reconciliation (positions/orders checked
     *                         against broker truth) came back clean. Only a clean reconciliation
     *                         observed on a day this block was set can release it — otherwise a
     *                         recovered/restarted process stays blocked until the next NY session,
     *                         even though nothing is actually wrong. */
    public void observeLiveSession(TradeDatabase database, String account, double equity, boolean brokerReconciled) {
        lock.lock();
        try {
            LocalDate today = LocalDate.now(clock);
            if (account == null || account.isBlank() || !validEquity(equity)) {
                recoveryBlockedDate = today;
                return;
            }
            if (!today.equals(checkpointDate)) {
                var previous = database.loadOwnedCheckpoint("alpaca", account, today);
                rolloverIfNewDay(equity);
                sessionDatabase = database;
                checkpointAccount = account;
                checkpointDate = today;
                pendingClaim = null;
                missingBaselineDate = null;
                checkpointOwned = true;
                if (today.equals(unboundTradeDate)) recoveryBlockedDate = today;
                if (previous.isPresent()) {
                    pendingClaim = previous.get();
                    var state = pendingClaim.state();
                    sessionStartEquity = state.baseline();
                    sessionLowEquity = state.low();
                    consecutiveLosses = state.losses();
                    recoveryBlockedDate = today;
                    checkpointOwned = false;
                } else if (!java.time.LocalTime.now(clock).isBefore(java.time.LocalTime.of(9, 30))) {
                    // A flat broker cannot reconstruct the opening equity, low or loss streak.
                    // Only independently verified inactivity during maintenance can seed a missing row.
                    missingBaselineDate = today;
                    checkpointOwned = false;
                    recoveryBlockedDate = today;
                }
            }
            if (!account.equals(checkpointAccount)) {
                recoveryBlockedDate = today;
                return;
            }
            observeEquity(equity);
            syncSessionTrip(database, "alpaca", account);
            // Reconciliation and checkpoint CAS cannot establish that the old writer stopped.
            if ((!checkpointOwned && pendingClaim == null) || database != sessionDatabase
                    || !database.reserveRiskWriter(account, checkpointWriter)) {
                recoveryBlockedDate = today;
                return;
            }
            if (brokerReconciled && today.equals(recoveryBlockedDate)) {
                if (!checkpointOwned) {
                    if (pendingClaim == null || !database.claimRiskCheckpoint(account, today, pendingClaim,
                            checkpointWriter, sessionLowEquity)) {
                        pendingClaim = null;
                        return;
                    }
                    checkpointOwned = true;
                    pendingClaim = null;
                }
                recoveryBlockedDate = null;
            }
            if (!today.equals(recoveryBlockedDate)) saveCheckpoint();
        } catch (RuntimeException failure) {
            recoveryBlockedDate = LocalDate.now(clock);
            throw failure;
        } finally {
            lock.unlock();
        }
    }

    /** No network I/O under the lock. An existing checkpoint (even a stale claim) is never eligible. */
    public boolean needsIdleProof() {
        lock.lock();
        try {
            LocalDate today = LocalDate.now(clock);
            return today.equals(missingBaselineDate) && today.equals(recoveryBlockedDate)
                    && !today.equals(unboundTradeDate) && !checkpointOwned && pendingClaim == null
                    && tripped == null && !equityUnavailable && consecutiveLosses == 0;
        } finally {
            lock.unlock();
        }
    }

    public boolean bindVerifiedIdleSession(TradeDatabase db, String account, LocalDate day, double equity) {
        lock.lock();
        try {
            if (!needsIdleProof() || !day.equals(checkpointDate) || db != sessionDatabase
                    || !checkpointAccount.equals(account) || !validEquity(equity)
                    || equity != sessionStartEquity || equity != sessionLowEquity
                    || !db.reserveRiskWriter(account, checkpointWriter)
                    || !db.insertIdleRiskCheckpoint(account, day, checkpointWriter, equity)) return false;
            checkpointOwned = true;
            missingBaselineDate = null;
            syncSessionTrip(db, "alpaca", account);
            recoveryBlockedDate = null;
            return !shouldHaltEntries();
        } finally {
            lock.unlock();
        }
    }

    public boolean reserveForNextSession(TradeDatabase db, String account) {
        return account != null && !account.isBlank() && db.reserveRiskWriter(account, checkpointWriter);
    }

    private void persistObservedRisk() {
        if (tripped != null) syncSessionTrip(sessionDatabase, "alpaca", checkpointAccount);
        saveCheckpoint();
    }

    private void saveCheckpoint() {
        if (!checkpointOwned) return;
        sessionDatabase.saveRiskCheckpoint("alpaca", checkpointAccount, checkpointDate, checkpointWriter,
                new SessionRiskCheckpoint(sessionStartEquity, sessionLowEquity, consecutiveLosses));
    }

    public boolean shouldHaltEntries() {
        lock.lock();
        try {
            return tripped != null || equityUnavailable || LocalDate.now(clock).equals(recoveryBlockedDate);
        } finally {
            lock.unlock();
        }
    }

    public TripReason tripReason() {
        lock.lock();
        try {
            if (tripped != null) return tripped;
            if (LocalDate.now(clock).equals(recoveryBlockedDate)) return TripReason.SESSION_HISTORY_UNVERIFIED;
            return equityUnavailable ? TripReason.EQUITY_UNAVAILABLE : null;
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
