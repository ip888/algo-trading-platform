package com.trading.risk;

import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import static org.junit.jupiter.api.Assertions.*;

class MiddaySessionRecoveryTest {
    private CircuitBreakerState breaker(String instant) {
        return new CircuitBreakerState(3, 0.05, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test void restartRestoresObservedLowAndStreakButRequiresBrokerReconciliation(@TempDir Path dir) {
        String file = dir.resolve("risk.db").toString();
        try (var db = new TradeDatabase(file)) {
            var original = breaker("2026-12-03T13:00:00Z");
            original.observeLiveSession(db, "acct", 1000);
            original.observeLiveSession(db, "acct", 975);
            original.recordTrade(-1);
            original.recordTrade(-2);
            assertFalse(original.shouldHaltEntries());
        }
        try (var db = new TradeDatabase(file)) {
            var restored = breaker("2026-12-03T17:00:00Z");
            restored.observeLiveSession(db, "acct", 995);
            assertEquals(0.025, restored.getSessionDrawdownPct(), 1e-10);
            assertEquals(2, restored.getConsecutiveLosses());
            assertEquals(CircuitBreakerState.TripReason.SESSION_HISTORY_UNVERIFIED, restored.tripReason());
            assertTrue(restored.shouldHaltEntries());
            restored.observeLiveSession(db, "acct", 940);
            assertEquals(CircuitBreakerState.TripReason.SESSION_DRAWDOWN, restored.tripReason());
        }
    }

    @Test void intradayLegacyDatabaseAndUnavailableCheckpointBlockEntries(@TempDir Path dir) {
        var fresh = breaker("2026-12-03T15:00:00Z");
        var db = new TradeDatabase(dir.resolve("risk.db").toString());
        try (db) {
            fresh.observeLiveSession(db, "acct", 1000);
            assertTrue(fresh.shouldHaltEntries());
        }
        var unavailable = breaker("2026-12-03T13:00:00Z");
        assertThrows(IllegalStateException.class, () -> unavailable.observeLiveSession(db, "acct", 1000));
        assertTrue(unavailable.shouldHaltEntries());
    }

    @Test void competingManagerCannotOverwriteTheActiveWritersStreak(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("risk.db").toString())) {
            var first = breaker("2026-12-03T13:00:00Z");
            var second = breaker("2026-12-03T13:00:01Z");
            first.observeLiveSession(db, "acct", 1000);
            first.recordTrade(-1);
            second.observeLiveSession(db, "acct", 1000);
            assertTrue(second.shouldHaltEntries());
            second.recordTrade(1);
            assertEquals(1, db.loadRiskCheckpoint("alpaca", "acct",
                    java.time.LocalDate.of(2026, 12, 3)).orElseThrow().losses());
        }
    }

    @Test void aTripFromAnExitIsCommittedBeforeTheNextProfileCycle(@TempDir Path dir) {
        try (var db = new TradeDatabase(dir.resolve("risk.db").toString())) {
            var original = breaker("2026-12-03T13:00:00Z");
            original.observeLiveSession(db, "acct", 1000);
            for (int i = 0; i < 3; i++) original.recordTrade(-1);
            var restored = breaker("2026-12-03T17:00:00Z");
            restored.observeLiveSession(db, "acct", 1000);
            assertEquals(CircuitBreakerState.TripReason.CONSECUTIVE_LOSSES, restored.tripReason());
            assertEquals(3, restored.getConsecutiveLosses());
        }
    }
}
