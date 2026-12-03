package com.trading.risk;

import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class CircuitBreakerStartupTest {
    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final Instant START = Instant.parse("2026-12-01T15:00:00Z");

    private CircuitBreakerState breaker() {
        return new CircuitBreakerState(3, 0.05, Clock.fixed(START, NY));
    }

    @Test void nonFiniteRealizedOutcomePreservesStreakAndBlocksUntilSessionReset() {
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            var cb = breaker();
            cb.updateEquity(10_000);
            cb.recordTrade(-10);
            cb.recordTrade(invalid);
            assertEquals(1, cb.getConsecutiveLosses());
            cb.updateEquity(10_010);
            cb.recordTrade(10);
            assertTrue(cb.shouldHaltEntries());
            assertEquals(CircuitBreakerState.TripReason.TRADE_OUTCOME_UNAVAILABLE, cb.tripReason());
            cb.resetForNewSession(10_010);
            assertFalse(cb.shouldHaltEntries());
        }
    }

    @Test void invalidOutcomeCannotOverwriteAnExistingDrawdownTrip() {
        var cb = breaker();
        cb.updateEquity(10_000);
        cb.updateEquity(9_400);
        cb.recordTrade(Double.POSITIVE_INFINITY);
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
    }

    @Test void productionRolloverThenUpdateSequenceArmsDrawdownOnStartupDay() {
        var cb = breaker();
        cb.rolloverIfNewDay(10_000);
        cb.updateEquity(10_000);
        assertFalse(cb.shouldHaltEntries());
        cb.rolloverIfNewDay(9_400);
        cb.updateEquity(9_400);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
        assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
    }

    @Test void directFirstEquityUpdateAlsoInitializesBaseline() {
        var cb = breaker();
        cb.updateEquity(10_000);
        cb.updateEquity(9_400);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
    }

    @Test void unobservedEquityBlocksEntriesWithoutClaimingARealLossTrip() {
        var cb = breaker();
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.EQUITY_UNAVAILABLE, cb.tripReason());
        cb.rolloverIfNewDay(10_000);
        assertFalse(cb.shouldHaltEntries());
        assertNull(cb.tripReason());
    }

    @Test void invalidFirstObservationsCannotPoisonTheLaterValidBaseline() {
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, 0, -1}) {
            var cb = breaker();
            cb.rolloverIfNewDay(invalid);
            cb.updateEquity(invalid);
            assertTrue(cb.shouldHaltEntries(), "invalid=" + invalid);
            assertEquals(CircuitBreakerState.TripReason.EQUITY_UNAVAILABLE, cb.tripReason());
            cb.updateEquity(10_000);
            cb.updateEquity(9_400);
            assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
            assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
        }
    }

    @Test void invalidObservationTemporarilyHaltsButDoesNotRebaseEquity() {
        var cb = breaker();
        cb.resetForNewSession(10_000);
        cb.updateEquity(Double.NaN);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.EQUITY_UNAVAILABLE, cb.tripReason());
        cb.updateEquity(9_400);
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
        assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
    }

    @Test void validRecoveryWithoutLossRestoresAvailability() {
        var cb = breaker();
        cb.resetForNewSession(10_000);
        cb.updateEquity(Double.POSITIVE_INFINITY);
        assertTrue(cb.shouldHaltEntries());
        cb.updateEquity(10_100);
        assertFalse(cb.shouldHaltEntries());
        assertNull(cb.tripReason());
    }

    @Test void invalidResetNeverClearsAnExistingDrawdownTripOrBaseline() {
        var cb = breaker();
        cb.resetForNewSession(10_000);
        cb.updateEquity(9_400);
        cb.resetForNewSession(Double.NaN);
        cb.updateEquity(11_000);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
        assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
    }

    @Test void repeatedSameDayRolloverDoesNotForgetEarlierLossesOrBaseline() {
        var cb = breaker();
        cb.rolloverIfNewDay(10_000);
        cb.recordTrade(-20);
        cb.rolloverIfNewDay(9_700);
        cb.rolloverIfNewDay(9_400);
        assertEquals(1, cb.getConsecutiveLosses());
        assertEquals(0.06, cb.getSessionDrawdownPct(), 1e-12);
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
    }

    @Test void firstValidEquityDoesNotClearLossStreakRecordedBeforeItArrived() {
        var cb = breaker();
        cb.recordTrade(-20);
        cb.recordTrade(-20);
        cb.recordTrade(-20);
        cb.rolloverIfNewDay(10_000);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(3, cb.getConsecutiveLosses());
        assertEquals(CircuitBreakerState.TripReason.CONSECUTIVE_LOSSES, cb.tripReason());
    }

    @Test void midnightRolloverUsesNewYorkRatherThanUtcAndArmsNewBaseline() {
        var now = new AtomicReference<>(Instant.parse("2026-12-02T04:59:59Z"));
        var cb = new CircuitBreakerState(2, 0.05, new MutableClock(now, ZoneId.of("UTC")));
        cb.resetForNewSession(10_000);
        cb.recordTrade(-20);
        cb.recordTrade(-20);
        cb.rolloverIfNewDay(11_000);
        assertTrue(cb.shouldHaltEntries(), "UTC date changed, NY date has not");
        now.set(Instant.parse("2026-12-02T05:00:00Z"));
        cb.rolloverIfNewDay(11_000);
        assertFalse(cb.shouldHaltEntries());
        assertEquals(0, cb.getConsecutiveLosses());
        cb.updateEquity(10_400);
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
        assertEquals(600.0 / 11_000, cb.getSessionDrawdownPct(), 1e-12);
    }

    @Test void newDateWithUnknownEquityRemainsBlockedUntilValidObservation() {
        var now = new AtomicReference<>(START);
        var cb = new CircuitBreakerState(2, 0.05, new MutableClock(now, NY));
        cb.resetForNewSession(10_000);
        cb.updateEquity(9_000);
        now.set(Instant.parse("2026-12-02T15:00:00Z"));
        cb.rolloverIfNewDay(Double.NaN);
        assertTrue(cb.shouldHaltEntries());
        assertEquals(CircuitBreakerState.TripReason.EQUITY_UNAVAILABLE, cb.tripReason());
        cb.rolloverIfNewDay(11_000);
        assertFalse(cb.shouldHaltEntries());
        cb.updateEquity(10_400);
        assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, cb.tripReason());
    }

    @Test void nonFiniteConfiguredThresholdIsRejected() {
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> new CircuitBreakerState(3, invalid));
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;
        private MutableClock(AtomicReference<Instant> now, ZoneId zone) { this.now = now; this.zone = zone; }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId value) { return new MutableClock(now, value); }
        @Override public Instant instant() { return now.get(); }
    }
}
